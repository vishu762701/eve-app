package org.telegram.ui.eve.auth;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.Spanned;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LoginActivity;
import org.telegram.ui.TopicsFragment;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminConfigSubScreens;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Coordinates Telegram MTProto connectivity alongside EVE's Firebase / Cloudflare Worker session.
 *
 * Dual-session invariants:
 *  - Both Debug and Release builds target Production DC (`shouldUseTestDc() == false`) because Telegram
 *    disabled +99966XYYYY Test DC accounts; `recoverStuckTestDcIfNeeded(...)` returns stale Test DC clients to Production.
 *  - Real MTProto sessions are tracked separately from EVE's synthetic in-memory UI mirror user so
 *    EveAuthManager.ensureLocalUiUser(...) never overwrites a real Telegram UserConfig / MessagesController user.
 *  - Disconnecting Telegram MTProto never signs out of Firebase / EVE Exams / Admin Control Center.
 */
public final class EveTelegramSessionManager {

    private static final String PREFS_NAME = "eve_telegram_session";
    private static final String KEY_REAL_MTPROTO_PREFIX = "real_mtproto_account_";
    private static final String KEY_REAL_USER_ID_PREFIX = "real_mtproto_uid_";
    private static final String KEY_BOUND_EMAIL_PREFIX = "tg_uid_";
    private static final String KEY_BOUND_EMAIL_SUFFIX = "_bound_email";

    private static volatile EveTelegramSessionManager instance;

    private EveTelegramSessionManager() {
    }

    public static EveTelegramSessionManager getInstance() {
        EveTelegramSessionManager local = instance;
        if (local == null) {
            synchronized (EveTelegramSessionManager.class) {
                local = instance;
                if (local == null) {
                    local = new EveTelegramSessionManager();
                    instance = local;
                }
            }
        }
        return local;
    }

    /**
     * Production DC is the default across both Debug and Release builds because Telegram disabled
     * +99966XYYYY Test DC accounts.
     */
    public static boolean shouldUseTestDc() {
        return false;
    }

    /**
     * Pure-Java helper distinguishing a real MTProto client user from EVE's synthetic placeholder ID.
     */
    public static boolean isRealMtprotoUserId(boolean clientActivated, long clientUserId, long eveSyntheticUserId) {
        if (!clientActivated || clientUserId <= 0L) {
            return false;
        }
        return eveSyntheticUserId <= 0L || clientUserId != eveSyntheticUserId;
    }

    /**
     * Sanitizes an optional @username or t.me link into a bare Telegram username for openByUserName.
     */
    @NonNull
    public static String sanitizeUsernameForResolve(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.trim();
        if (cleaned.isEmpty()) {
            return "";
        }
        cleaned = cleaned.replaceFirst("(?i)^https?://(www\\.)?t\\.me/", "");
        cleaned = cleaned.replaceFirst("(?i)^t\\.me/", "");
        int q = cleaned.indexOf('?');
        if (q >= 0) {
            cleaned = cleaned.substring(0, q);
        }
        cleaned = cleaned.replaceAll("^/+", "").replaceAll("/+$", "").replaceAll("^@+", "").trim();
        if (!cleaned.matches("[a-zA-Z0-9_]{3,32}")) {
            return "";
        }
        return cleaned;
    }

    @Nullable
    private static SharedPreferences getPrefs() {
        Context ctx = ApplicationLoader.applicationContext;
        return ctx != null ? ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) : null;
    }

    public boolean isRealMtprotoSession(int account) {
        try {
            UserConfig userConfig = UserConfig.getInstance(account);
            if (userConfig == null || !userConfig.isClientActivated() || userConfig.getCurrentUser() == null) {
                return false;
            }
            long clientUserId = userConfig.getClientUserId();
            long syntheticId = EveAuthManager.getInstance().getEffectiveUiUserId();
            if (!isRealMtprotoUserId(true, clientUserId, syntheticId)) {
                return false;
            }
            SharedPreferences prefs = getPrefs();
            if (prefs != null && prefs.getBoolean(KEY_REAL_MTPROTO_PREFIX + account, false)) {
                return true;
            }
            // Persisted UserConfig.currentUser from LoginActivity also proves a real MTProto login.
            return true;
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: isRealMtprotoSession check failed", t);
            return false;
        }
    }

    @NonNull
    private static String boundEmailKey(long tgUserId) {
        return KEY_BOUND_EMAIL_PREFIX + tgUserId + KEY_BOUND_EMAIL_SUFFIX;
    }

    @Nullable
    public static String normalizeEmail(@Nullable String email) {
        if (email == null) {
            return null;
        }
        String trimmed = email.trim().toLowerCase(java.util.Locale.US);
        return trimmed.isEmpty() ? null : trimmed;
    }

    public void bindEmailToTelegramUser(long tgUserId, @Nullable String email) {
        if (tgUserId <= 0L) {
            return;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return;
        }
        String normalized = normalizeEmail(email);
        if (normalized == null) {
            prefs.edit().remove(boundEmailKey(tgUserId)).apply();
        } else {
            prefs.edit().putString(boundEmailKey(tgUserId), normalized).apply();
        }
    }

    public void bindEmailToAccountIfReal(int account, @Nullable String email) {
        if (!isRealMtprotoSession(account)) {
            return;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        if (user != null && user.id > 0L) {
            bindEmailToTelegramUser(user.id, email);
        }
    }

    @Nullable
    public String getBoundEmailForTelegramUser(long tgUserId) {
        if (tgUserId <= 0L) {
            return null;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return null;
        }
        return normalizeEmail(prefs.getString(boundEmailKey(tgUserId), null));
    }

    @Nullable
    public String getBoundEmailForAccount(int account) {
        if (!isRealMtprotoSession(account)) {
            return null;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        return user != null && user.id > 0L ? getBoundEmailForTelegramUser(user.id) : null;
    }

    public void clearBoundEmailForAccount(int account) {
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        if (user != null && user.id > 0L) {
            bindEmailToTelegramUser(user.id, null);
        }
    }

    public boolean isEmailBoundToAnyOtherTelegramUser(@Nullable String email, long currentTgUserId) {
        String normalized = normalizeEmail(email);
        if (normalized == null) {
            return false;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return false;
        }
        String currentKey = currentTgUserId > 0L ? boundEmailKey(currentTgUserId) : null;
        for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith(KEY_BOUND_EMAIL_PREFIX) || !key.endsWith(KEY_BOUND_EMAIL_SUFFIX)) {
                continue;
            }
            if (key.equals(currentKey)) {
                continue;
            }
            Object val = entry.getValue();
            if (val instanceof String && normalized.equals(normalizeEmail((String) val))) {
                return true;
            }
        }
        return false;
    }

    public int countRealMtprotoAccountsExcluding(int excludedAccount) {
        int count = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (a != excludedAccount && isRealMtprotoSession(a)) {
                count++;
            }
        }
        return count;
    }

    public int findAvailableAccountSlotForLogin() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig uc = UserConfig.getInstance(a);
            if (!uc.isClientActivated() || !isRealMtprotoSession(a)) {
                return a;
            }
        }
        return -1;
    }

    public void prepareFreeSlotForLogin(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        try {
            ConnectionsManager cm = ConnectionsManager.getInstance(account);
            if (cm != null) {
                if (shouldUseTestDc() && !cm.isTestBackend()) {
                    cm.switchBackend(false);
                } else if (!shouldUseTestDc() && cm.isTestBackend()) {
                    cm.switchBackend(false);
                }
            }
            UserConfig uc = UserConfig.getInstance(account);
            if (uc.isClientActivated() && !isRealMtprotoSession(account)) {
                uc.clearConfig();
            }
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: prepareFreeSlotForLogin failed", t);
        }
    }

    public void onTelegramAuthSuccess(int account, @Nullable TLRPC.User user) {
        try {
            SharedPreferences prefs = getPrefs();
            if (prefs != null) {
                prefs.edit()
                        .putBoolean(KEY_REAL_MTPROTO_PREFIX + account, true)
                        .putLong(KEY_REAL_USER_ID_PREFIX + account, user != null ? user.id : 0L)
                        .apply();
            }
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.mainUserInfoChanged);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsUnreadCounterChanged);

            EveAuthManager auth = EveAuthManager.getInstance();
            long tgUid = user != null ? user.id : 0L;
            String existingBound = getBoundEmailForTelegramUser(tgUid);
            String currentFbEmail = auth.getCurrentFirebaseEmail();
            if (existingBound != null && currentFbEmail != null && existingBound.equalsIgnoreCase(currentFbEmail)) {
                auth.refreshSessionSilentlyIfSignedIn();
            } else if (existingBound == null
                    && currentFbEmail != null
                    && tgUid > 0L
                    && countRealMtprotoAccountsExcluding(account) == 0
                    && !isEmailBoundToAnyOtherTelegramUser(currentFbEmail, tgUid)) {
                // First-time Telegram link right after initial Google sign-in: bind this initial account cleanly.
                bindEmailToTelegramUser(tgUid, currentFbEmail);
                auth.refreshSessionSilentlyIfSignedIn();
            } else {
                // Never auto-bind an existing Gmail (especially Admin Gmail) to a 2nd or unbound Telegram account.
                auth.onActiveTelegramAccountChanged(account);
            }
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: onTelegramAuthSuccess failed", t);
        }
    }

    @Nullable
    public String getLinkedTelegramUserId(int account) {
        if (!isRealMtprotoSession(account)) {
            return null;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        return user != null && user.id > 0 ? String.valueOf(user.id) : null;
    }

    @Nullable
    public String getLinkedTelegramUsername(int account) {
        if (!isRealMtprotoSession(account)) {
            return null;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        if (user == null) {
            return null;
        }
        String username = UserObject.getPublicUsername(user);
        return !TextUtils.isEmpty(username) ? username.trim() : "";
    }

    @Nullable
    public String getLinkedTelegramPhone(int account) {
        if (!isRealMtprotoSession(account)) {
            return null;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        if (user == null || TextUtils.isEmpty(user.phone)) {
            return null;
        }
        String digits = user.phone.trim();
        return digits.startsWith("+") ? digits : ("+" + digits);
    }

    @Nullable
    public String getLinkedTelegramDisplayName(int account) {
        if (!isRealMtprotoSession(account)) {
            return null;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        if (user == null) {
            return null;
        }
        String name = UserObject.getUserName(user);
        return !TextUtils.isEmpty(name) ? name.trim() : null;
    }

    @Nullable
    public String getLinkedTelegramBio(int account) {
        if (!isRealMtprotoSession(account)) {
            return null;
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        if (user == null) {
            return null;
        }
        TLRPC.UserFull full = MessagesController.getInstance(account).getUserFull(user.id);
        return full != null && full.about != null ? full.about.trim() : null;
    }

    /**
     * Automatically recovers any device previously switched to Test DC when no real MTProto session
     * is active, without requiring app reinstall or clearing app data.
     */
    public void recoverStuckTestDcIfNeeded(int account) {
        try {
            if (shouldUseTestDc() || isRealMtprotoSession(account)) {
                return;
            }
            ConnectionsManager cm = ConnectionsManager.getInstance(account);
            if (cm != null && cm.isTestBackend()) {
                cm.switchBackend(false);
            }
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: recoverStuckTestDcIfNeeded failed", t);
        }
    }

    public void launchTelegramLogin(@Nullable BaseFragment host) {
        if (host == null || host.getParentActivity() == null) {
            return;
        }
        final int account = UserConfig.selectedAccount;
        try {
            prepareFreeSlotForLogin(account);
            host.presentFragment(new LoginActivity(account));
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: launchTelegramLogin failed", t);
        }
    }

    public void disconnectTelegramSession(@Nullable BaseFragment host, @Nullable Runnable onDisconnected) {
        if (host == null || host.getParentActivity() == null) {
            return;
        }
        final int account = UserConfig.selectedAccount;
        try {
            SharedPreferences prefs = getPrefs();
            if (prefs != null) {
                prefs.edit()
                        .remove(KEY_REAL_MTPROTO_PREFIX + account)
                        .remove(KEY_REAL_USER_ID_PREFIX + account)
                        .apply();
            }
            MessagesController.getInstance(account).performLogout(1);
            if (EveAuthManager.getInstance().isSignedInAccount()) {
                EveAuthManager.getInstance().ensureLocalUiUser(account);
            }
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.mainUserInfoChanged);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsUnreadCounterChanged);
            if (onDisconnected != null) {
                AndroidUtilities.runOnUIThread(onDisconnected);
            }
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: disconnectTelegramSession failed", t);
        }
    }

    public void confirmAndDisconnect(@Nullable BaseFragment host, @Nullable Runnable onDisconnected) {
        if (host == null) {
            return;
        }
        Activity activity = host.getParentActivity();
        if (activity == null) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity, host.getResourceProvider())
                .setTitle("Disconnect Telegram Chat")
                .setMessage("Your Telegram Chat session will be signed out. Your EVE Exams, Mock Tests, and Google account remain signed in.")
                .setPositiveButton("Disconnect", (d, w) -> disconnectTelegramSession(host, onDisconnected))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        host.showDialog(dialog);
        dialog.makeRed(AlertDialog.BUTTON_POSITIVE);
    }

    @NonNull
    public String getConnectionStatusSubtitle(int account) {
        if (!isRealMtprotoSession(account)) {
            return "Not Connected — Tap to Connect";
        }
        boolean isTestDc = false;
        try {
            isTestDc = ConnectionsManager.getInstance(account).isTestBackend();
        } catch (Throwable ignored) {
        }
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        String handle = user != null ? UserObject.getPublicUsername(user) : null;
        StringBuilder sb = new StringBuilder("Connected");
        if (isTestDc) {
            sb.append(" • Test DC");
        }
        if (!TextUtils.isEmpty(handle)) {
            sb.append(" (@").append(handle).append(")");
        } else if (user != null && !TextUtils.isEmpty(user.phone)) {
            sb.append(" (+").append(user.phone).append(")");
        }
        return sb.toString();
    }

    @NonNull
    public static Bundle buildAnnouncementsChatArgs(
            @Nullable TLRPC.User user,
            @Nullable TLRPC.Chat chat,
            @Nullable EveBackendClient.AppConfigResult cfg) {
        Bundle args = new Bundle();
        if (chat != null) {
            args.putLong("chat_id", chat.id);
        } else if (user != null) {
            args.putLong("user_id", user.id);
        }
        args.putBoolean("eve_announcements_override", true);
        String channelName = cfg != null && !TextUtils.isEmpty(cfg.announcementChannelName)
                ? cfg.announcementChannelName : "Announcements";
        args.putString("eve_channel_name", channelName);
        args.putString("eve_channel_avatar_url", cfg != null && cfg.announcementChannelAvatarUrl != null ? cfg.announcementChannelAvatarUrl : "");
        args.putString("eve_channel_avatar_emoji", cfg != null && cfg.announcementChannelAvatarEmoji != null ? cfg.announcementChannelAvatarEmoji : "");
        return args;
    }

    @Nullable
    public static ArrayList<TLRPC.MessageEntity> extractCustomEmojiEntities(@Nullable CharSequence decoded) {
        if (!(decoded instanceof Spanned)) {
            return null;
        }
        Spanned spanned = (Spanned) decoded;
        AnimatedEmojiSpan[] spans = spanned.getSpans(0, spanned.length(), AnimatedEmojiSpan.class);
        if (spans == null || spans.length == 0) {
            return null;
        }
        Arrays.sort(spans, Comparator.comparingInt(spanned::getSpanStart));
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        for (AnimatedEmojiSpan span : spans) {
            if (span == null || span.getDocumentId() == 0L) {
                continue;
            }
            int start = spanned.getSpanStart(span);
            int end = spanned.getSpanEnd(span);
            if (start < 0 || end <= start) {
                continue;
            }
            TLRPC.TL_messageEntityCustomEmoji entity = new TLRPC.TL_messageEntityCustomEmoji();
            entity.offset = start;
            entity.length = end - start;
            entity.document_id = span.getDocumentId();
            entities.add(entity);
        }
        return entities.isEmpty() ? null : entities;
    }

    /**
     * Returns true when a decoded broadcast message contains custom animated emoji entities
     * and the sender's Telegram account does not have Telegram Premium (meaning Telegram servers
     * would strip them to fallback glyphs such as 🔤 in public channels).
     */
    public static boolean shouldWarnNonPremiumCustomEmoji(
            @Nullable CharSequence decoded,
            boolean isSenderTelegramPremium) {
        if (isSenderTelegramPremium) {
            return false;
        }
        ArrayList<TLRPC.MessageEntity> entities = extractCustomEmojiEntities(decoded);
        return entities != null && !entities.isEmpty();
    }

    public void openAnnouncementsDestination(@Nullable BaseFragment host) {
        if (host == null || host.getParentActivity() == null) {
            return;
        }
        EveBackendClient.AppConfigResult cachedCfg = EveExamRepository.getInstance().getCachedAppConfig();
        if (cachedCfg != null && !sanitizeUsernameForResolve(cachedCfg.officialTelegramChannelUsername).isEmpty()) {
            openAnnouncementsWithConfig(host, cachedCfg);
            return;
        }
        final AlertDialog[] progressHolder = new AlertDialog[1];
        Activity act = host.getParentActivity();
        if (act != null && !act.isFinishing()) {
            progressHolder[0] = new AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER);
            progressHolder[0].setCanCancel(true);
            progressHolder[0].showDelayed(300);
        }
        EveExamRepository.getInstance().fetchAppConfig((freshCfg, err) -> AndroidUtilities.runOnUIThread(() -> {
            if (progressHolder[0] != null) {
                try {
                    progressHolder[0].dismiss();
                } catch (Throwable ignored) {
                }
            }
            if (host.isFragmentFinishing() || host.getParentActivity() == null) {
                return;
            }
            openAnnouncementsWithConfig(host, freshCfg != null ? freshCfg : cachedCfg);
        }));
    }

    private void openAnnouncementsWithConfig(
            @NonNull BaseFragment host,
            @Nullable EveBackendClient.AppConfigResult cfg) {
        Activity activity = host.getParentActivity();
        if (activity == null || host.isFragmentFinishing()) {
            return;
        }
        String channelUsername = cfg != null ? sanitizeUsernameForResolve(cfg.officialTelegramChannelUsername) : "";
        if (channelUsername.isEmpty()) {
            showUnlinkedAnnouncementsNotice(host);
            return;
        }
        final int account = UserConfig.selectedAccount;
        if (!isRealMtprotoSession(account)) {
            openTelegramLinkExternal(host, channelUsername);
            return;
        }
        resolveAndOpenAnnouncementsChannel(host, account, channelUsername, cfg);
    }

    private void showUnlinkedAnnouncementsNotice(@NonNull BaseFragment host) {
        Activity activity = host.getParentActivity();
        if (activity == null || host.isFragmentFinishing()) {
            return;
        }
        if (EveAdminConfig.isAdminAvailable()) {
            AlertDialog.Builder builder = new AlertDialog.Builder(activity, host.getResourceProvider());
            builder.setTitle("Announcements");
            builder.setMessage("Announcements channel is not linked yet. Link your Telegram channel @username to enable announcements.");
            builder.setPositiveButton("Link Channel", (d, w) -> {
                EveAdminModels.AppConfigModel adminCfg = EveAdminRepository.getInstance().getCachedAppConfig();
                host.presentFragment(new EveAdminConfigSubScreens.TelegramLinksSubFragment(adminCfg, null));
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            host.showDialog(builder.create());
            return;
        }
        if (host.getParentLayout() != null) {
            BulletinFactory.of(host).createSimpleBulletin(R.raw.info, "Announcements channel is not linked yet.").show();
        } else {
            AlertDialog.Builder builder = new AlertDialog.Builder(activity, host.getResourceProvider());
            builder.setTitle("Announcements");
            builder.setMessage("Announcements channel is not linked yet.");
            builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
            host.showDialog(builder.create());
        }
    }

    private void resolveAndOpenAnnouncementsChannel(
            @NonNull BaseFragment host,
            int account,
            @NonNull String channelUsername,
            @Nullable EveBackendClient.AppConfigResult cfg) {
        MessagesController mc = MessagesController.getInstance(account);
        TLObject cached = mc.getUserOrChat(channelUsername);
        TLRPC.Chat cachedChat = cached instanceof TLRPC.Chat && !((TLRPC.Chat) cached).min ? (TLRPC.Chat) cached : null;
        TLRPC.User cachedUser = cached instanceof TLRPC.User && !((TLRPC.User) cached).min ? (TLRPC.User) cached : null;
        if (cachedChat != null || cachedUser != null) {
            host.presentFragment(new ChatActivity(buildAnnouncementsChatArgs(cachedUser, cachedChat, cfg)));
            return;
        }

        Activity activity = host.getParentActivity();
        if (activity == null || host.isFragmentFinishing()) {
            return;
        }
        AlertDialog progressDialog = new AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER);
        final boolean[] canceled = new boolean[]{false};
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = channelUsername;
        final int reqId = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            try {
                progressDialog.dismiss();
            } catch (Throwable ignored) {
            }
            if (canceled[0] || host.isFragmentFinishing() || host.getParentActivity() == null) {
                return;
            }
            if (error == null && response instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer res = (TLRPC.TL_contacts_resolvedPeer) response;
                mc.putUsers(res.users, false);
                mc.putChats(res.chats, false);
                long peerId = MessageObject.getPeerId(res.peer);
                TLRPC.Chat chat = peerId < 0 ? mc.getChat(-peerId) : null;
                TLRPC.User user = peerId > 0 ? mc.getUser(peerId) : null;
                if (chat != null || user != null) {
                    host.presentFragment(new ChatActivity(buildAnnouncementsChatArgs(user, chat, cfg)));
                    return;
                }
            }
            if (!openTelegramLinkExternal(host, channelUsername) && host.getParentLayout() != null) {
                BulletinFactory.of(host).createErrorBulletin(LocaleController.getString(R.string.NoUsernameFound)).show();
            }
        }));
        progressDialog.setOnCancelListener(dialog -> {
            canceled[0] = true;
            ConnectionsManager.getInstance(account).cancelRequest(reqId, true);
        });
        host.showDialog(progressDialog);
    }

    public void dispatchChannelBroadcastViaMtproto(
            int account,
            @Nullable String rawChannelUsername,
            @NonNull String title,
            @NonNull String message,
            @Nullable TLRPC.Document stickerDoc,
            long scheduledAtMs,
            @NonNull Utilities.Callback<Boolean> callback) {
        String channelUsername = sanitizeUsernameForResolve(rawChannelUsername);
        if (channelUsername.isEmpty() || !isRealMtprotoSession(account)) {
            AndroidUtilities.runOnUIThread(() -> callback.run(false));
            return;
        }
        String combined = !TextUtils.isEmpty(title) && !TextUtils.isEmpty(message)
                ? (title + "\n\n" + message)
                : (!TextUtils.isEmpty(title) ? title : message);
        MessagesController mc = MessagesController.getInstance(account);
        TLObject cached = mc.getUserOrChat(channelUsername);
        TLRPC.Chat cachedChat = cached instanceof TLRPC.Chat && !((TLRPC.Chat) cached).min ? (TLRPC.Chat) cached : null;
        if (cachedChat != null) {
            boolean sent = sendBroadcastMessageToChat(account, cachedChat, combined, stickerDoc, scheduledAtMs);
            AndroidUtilities.runOnUIThread(() -> callback.run(sent));
            return;
        }
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = channelUsername;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error == null && response instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer res = (TLRPC.TL_contacts_resolvedPeer) response;
                mc.putUsers(res.users, false);
                mc.putChats(res.chats, false);
                long peerId = MessageObject.getPeerId(res.peer);
                TLRPC.Chat chat = peerId < 0 ? mc.getChat(-peerId) : null;
                if (chat != null) {
                    callback.run(sendBroadcastMessageToChat(account, chat, combined, stickerDoc, scheduledAtMs));
                    return;
                }
            }
            callback.run(false);
        }));
    }

    private boolean sendBroadcastMessageToChat(
            int account,
            @NonNull TLRPC.Chat chat,
            @NonNull String combinedText,
            @Nullable TLRPC.Document stickerDoc,
            long scheduledAtMs) {
        if (!ChatObject.canPost(chat) && !ChatObject.canWriteToChat(chat)) {
            return false;
        }
        long dialogId = -chat.id;
        int scheduleDateSec = scheduledAtMs > System.currentTimeMillis() + 5_000L
                ? (int) (scheduledAtMs / 1000L)
                : 0;
        SendMessagesHelper helper = SendMessagesHelper.getInstance(account);
        boolean dispatched = false;
        if (!TextUtils.isEmpty(combinedText)) {
            CharSequence decoded = EveAnimatedEmojiHelper.decode(combinedText, null);
            String plainText = decoded != null ? decoded.toString() : combinedText;
            ArrayList<TLRPC.MessageEntity> entities = extractCustomEmojiEntities(decoded);
            helper.sendMessage(SendMessagesHelper.SendMessageParams.of(
                    plainText, dialogId, null, null, null, true, entities, null, null, true, scheduleDateSec, 0, null, false));
            dispatched = true;
        }
        if (stickerDoc instanceof TLRPC.TL_document) {
            helper.sendMessage(SendMessagesHelper.SendMessageParams.of(
                    (TLRPC.TL_document) stickerDoc, null, null, dialogId, null, null, null, null, null, null, true, scheduleDateSec, 0, 0, null, null, false));
            dispatched = true;
        }
        return dispatched;
    }

    public boolean openTelegramLinkExternal(@Nullable BaseFragment host, @Nullable String rawUsername) {
        if (host == null || host.getParentActivity() == null) {
            return false;
        }
        String target = sanitizeUsernameForResolve(rawUsername);
        if (target.isEmpty()) {
            return false;
        }
        try {
            org.telegram.messenger.browser.Browser.openUrl(host.getParentActivity(), "https://t.me/" + target);
            return true;
        } catch (Throwable t) {
            FileLog.e("EveTelegramSessionManager: openTelegramLinkExternal failed", t);
            return false;
        }
    }

    public boolean openOfficialSupportIfConnected(@Nullable BaseFragment host) {
        if (host == null || host.getParentActivity() == null) {
            return false;
        }
        EveBackendClient.AppConfigResult cfg = EveExamRepository.getInstance().getCachedAppConfig();
        String target = cfg != null ? sanitizeUsernameForResolve(cfg.officialTelegramSupportUsername) : "";
        if (target.isEmpty()) {
            return false;
        }
        final int account = UserConfig.selectedAccount;
        if (!isRealMtprotoSession(account)) {
            return openTelegramLinkExternal(host, target);
        }
        MessagesController.getInstance(account).openByUserName(target, host, 1);
        return true;
    }
}
