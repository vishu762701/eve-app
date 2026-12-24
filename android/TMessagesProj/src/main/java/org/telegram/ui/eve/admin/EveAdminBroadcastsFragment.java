/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Simplified Telegram Settings-style Admin Announcements Hub:
 * <ul>
 *     <li>Announcement Channel Identity (DP, animated emoji/sticker playback &amp; display name)</li>
 *     <li>Direct Official Telegram Channel link editor &amp; 1-tap open in Telegram</li>
 * </ul>
 * Removes legacy Posts / Quizzes / Scheduled tabs, search, and broadcast composer.
 */
public class EveAdminBroadcastsFragment extends BaseFragment {

    private static final int ID_RETRY = 101;
    static final int ID_CHANNEL_HEADER = 102;
    static final int ID_TELEGRAM_CHANNEL_USERNAME = 106;
    static final int ID_OPEN_TELEGRAM_CHANNEL = 109;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EveTelegramAvatarPicker channelAvatarPicker;
    @Nullable private EveAdminModels.AppConfigModel appConfig;
    private boolean loading = true;
    private boolean forbidden = false;
    private boolean destroyed = false;
    private String errorText = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminBroadcastsFragment() {
    }

    public EveAdminBroadcastsFragment(@SuppressWarnings("unused") boolean openComposerOnStart) {
    }

    public static boolean canSendBroadcasts(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    public static boolean canModerateQuizzes(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MODERATE_FEEDBACK,
                EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    @NonNull
    public static String normalizeTelegramChannelInput(@Nullable String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        if (cleaned.isEmpty()) return "";
        String lower = cleaned.toLowerCase(Locale.US);
        // Preserve private invite links (https://t.me/+<hash> or https://t.me/joinchat/<hash>)
        if (lower.startsWith("https://www.t.me/+") || lower.startsWith("http://www.t.me/+")
                || lower.startsWith("https://t.me/+") || lower.startsWith("http://t.me/+")
                || lower.startsWith("t.me/+")) {
            int plusIdx = cleaned.indexOf('+');
            String hash = cleaned.substring(plusIdx + 1).trim();
            int qIdx = hash.indexOf('?');
            if (qIdx >= 0) hash = hash.substring(0, qIdx);
            while (hash.endsWith("/")) hash = hash.substring(0, hash.length() - 1).trim();
            return hash.isEmpty() ? "" : ("https://t.me/+" + hash);
        }
        if (lower.startsWith("https://www.t.me/joinchat/") || lower.startsWith("http://www.t.me/joinchat/")
                || lower.startsWith("https://t.me/joinchat/") || lower.startsWith("http://t.me/joinchat/")
                || lower.startsWith("t.me/joinchat/")) {
            int idx = lower.indexOf("joinchat/") + "joinchat/".length();
            String hash = cleaned.substring(idx).trim();
            int qIdx = hash.indexOf('?');
            if (qIdx >= 0) hash = hash.substring(0, qIdx);
            while (hash.endsWith("/")) hash = hash.substring(0, hash.length() - 1).trim();
            return hash.isEmpty() ? "" : ("https://t.me/joinchat/" + hash);
        }
        if (cleaned.startsWith("+") && cleaned.length() > 1) {
            return "https://t.me/" + cleaned;
        }
        String user = EveAdminConfigSubScreens.normalizeTelegramUsername(cleaned);
        return user.isEmpty() ? "" : ("@" + user);
    }

    public static boolean isValidTelegramChannelInputOrEmpty(@Nullable String normalized) {
        if (normalized == null || normalized.isEmpty()) return true;
        if (normalized.startsWith("https://t.me/+")) {
            return normalized.substring("https://t.me/+".length()).matches("[A-Za-z0-9_-]{6,64}");
        }
        if (normalized.startsWith("https://t.me/joinchat/")) {
            return normalized.substring("https://t.me/joinchat/".length()).matches("[A-Za-z0-9_-]{6,64}");
        }
        if (normalized.startsWith("@")) {
            return EveAdminConfigSubScreens.isValidTelegramUsernameOrEmpty(normalized.substring(1));
        }
        return EveAdminConfigSubScreens.isValidTelegramUsernameOrEmpty(normalized);
    }

    @NonNull
    public static String buildTelegramChannelUrl(@Nullable String rawValue) {
        String normalized = normalizeTelegramChannelInput(rawValue);
        if (normalized.isEmpty()) return "";
        if (normalized.startsWith("https://t.me/")) return normalized;
        String clean = normalized.startsWith("@") ? normalized.substring(1) : normalized;
        return clean.isEmpty() ? "" : ("https://t.me/" + clean);
    }

    private boolean canSendBroadcasts() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected boolean useFadeDrawableForActionBar() {
        return false;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        EveAdminModels.AppConfigModel cachedCfg = repo.getCachedAppConfig();
        if (cachedCfg != null) {
            appConfig = cachedCfg;
            loading = false;
        }

        channelAvatarPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
            @Override
            public void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap) {
                uploadChannelAvatar(imageBytes, mimeType, null);
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                uploadChannelAvatar(fallbackPngBytes, mimeType, descriptor);
            }

            @Override
            public void onAnimatedStickerAvatarCaptured(
                    long stickersetId,
                    long stickersetAccessHash,
                    @Nullable String stickersetShortName,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickersetShortName, stickerId, backgroundColors, null);
                uploadChannelAvatar(fallbackPngBytes, mimeType, descriptor);
            }

            @Override
            public void onAvatarRemoved() {
                removeChannelAvatar();
            }
        });

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Announcements",
                resolveSubtitle(),
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        fragmentView = chrome.rootView;
        updateSubtitle();
        updateEmptyState();
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (channelAvatarPicker != null) {
            channelAvatarPicker.onResume();
        }
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        if (channelAvatarPicker != null) {
            channelAvatarPicker.onPause();
        }
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        if (channelAvatarPicker != null) {
            channelAvatarPicker.destroy();
            channelAvatarPicker = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (channelAvatarPicker != null) {
            channelAvatarPicker.onActivityResult(requestCode, resultCode, data);
        }
        super.onActivityResultFragment(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        if (channelAvatarPicker != null) {
            channelAvatarPicker.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
        super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
    }

    @NonNull
    private String resolveSubtitle() {
        if (forbidden) {
            return "Permission required";
        }
        String normalized = appConfig != null
                ? normalizeTelegramChannelInput(appConfig.officialTelegramChannelUsername)
                : "";
        if (!normalized.isEmpty()) {
            return normalized.startsWith("https://t.me/") ? "Private Channel Linked" : normalized;
        }
        return "Official Telegram Channel";
    }

    private void updateSubtitle() {
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(resolveSubtitle());
        }
    }

    private void reload() {
        final boolean allowBroadcasts = canSendBroadcasts();
        if (!allowBroadcasts) {
            loading = false;
            forbidden = true;
            errorText = "Permission required: Send Announcements.";
            updateSubtitle();
            updateList();
            return;
        }
        loading = appConfig == null;
        forbidden = false;
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = false;
                        errorText = "";
                        autoSync.markSynced();
                        if (data != null) {
                            appConfig = data;
                        }
                        updateSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load channel settings.";
                        EveErrorReporter.reportAsyncFailure("EveAdminBroadcastsFragment", "loadAppConfig", errorText, httpStatus);
                        if (appConfig != null) {
                            BulletinFactory.of(EveAdminBroadcastsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        updateEmptyState();
    }

    private void updateEmptyState() {
        if (chrome == null) return;
        if (!loading && forbidden) {
            chrome.showEmptyState(
                    "Permission Required",
                    "Your admin role cannot manage the official announcement channel.",
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    null,
                    null);
        } else {
            chrome.hideEmptyState();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);
        if (!canSendBroadcasts()) {
            return;
        }
        if (loading && appConfig == null) {
            for (int i = 0; i < 3; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }
        if (!errorText.isEmpty() && appConfig == null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Channel",
                    errorText,
                    "Retry"));
            return;
        }

        String chName = appConfig != null && !TextUtils.isEmpty(appConfig.announcementChannelName)
                ? appConfig.announcementChannelName : "Announcements";
        String chAvatar = appConfig != null ? appConfig.announcementChannelAvatarUrl : "";
        String chAvatarEmoji = appConfig != null ? appConfig.announcementChannelAvatarEmoji : "";
        EveAnimatedEmojiHelper.AnimatedAvatarSpec chAnimSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(chAvatarEmoji);
        StringBuilder profileSub = new StringBuilder();
        if (chAnimSpec != null) {
            profileSub.append("Animated DP ")
                    .append(chAnimSpec.isAnimationEnabled() ? "ON" : "OFF");
            if (chAnimSpec.isAnimationEnabled()) {
                profileSub.append(" (").append(EveAnimatedEmojiHelper.getPlaybackModeLabel(chAnimSpec.playbackMode)).append(")");
            }
            profileSub.append(" \u2022 ");
        }
        profileSub.append("Tap to edit Channel DP, Name & Animation");

        // Card 1: Announcement Channel identity
        items.add(UItem.asHeader("Announcement Channel"));
        items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                ID_CHANNEL_HEADER,
                "channel_identity",
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        "eve_announcements",
                        chName,
                        profileSub.toString(),
                        chAvatar,
                        chAvatarEmoji,
                        4,
                        "Edit",
                        EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
        items.add(UItem.asShadow(null));

        // Card 2: Linked Telegram Channel
        String normalizedLink = appConfig != null
                ? normalizeTelegramChannelInput(appConfig.officialTelegramChannelUsername)
                : "";
        String channelUrl = buildTelegramChannelUrl(normalizedLink);

        items.add(UItem.asHeader("Linked Telegram Channel"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TELEGRAM_CHANNEL_USERNAME,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.settings_channel,
                "Telegram Channel Link",
                normalizedLink.isEmpty() ? "Not linked yet \u2022 Tap to paste @username or t.me/ link" : normalizedLink,
                "Edit"));
        if (!channelUrl.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_OPEN_TELEGRAM_CHANNEL,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.filled_share,
                    "Open Channel",
                    channelUrl,
                    null));
        }
        items.add(UItem.asShadow("Supports @username, https://t.me/<username>, and private https://t.me/+<hash> invite links. Students open this channel directly."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || destroyed) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_CHANNEL_HEADER) {
            if (canSendBroadcasts()) {
                showChannelIdentityMenu(view);
            }
        } else if (item.id == ID_TELEGRAM_CHANNEL_USERNAME) {
            if (canSendBroadcasts()) {
                showEditTelegramChannelUsernameSheet();
            }
        } else if (item.id == ID_OPEN_TELEGRAM_CHANNEL) {
            openTelegramChannel();
        }
    }

    private void openTelegramChannel() {
        Activity activity = getParentActivity();
        if (activity == null || appConfig == null) return;
        String url = buildTelegramChannelUrl(appConfig.officialTelegramChannelUsername);
        if (url.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("Link a Telegram channel username first.").show();
            return;
        }
        try {
            org.telegram.messenger.browser.Browser.openUrl(activity, url);
        } catch (Throwable t) {
            FileLog.e("EveAdminBroadcastsFragment: openTelegramChannel failed", t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open Telegram channel.").show();
        }
    }

    private void showEditTelegramChannelUsernameSheet() {
        Activity activity = getParentActivity();
        if (destroyed || activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        int dialogBg = Theme.getColor(Theme.key_dialogBackground, rp);
        int textBlack = Theme.getColor(Theme.key_dialogTextBlack, rp);
        int textGray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        int btnBg = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnBgPressed = Theme.getColor(Theme.key_featuredStickers_addButtonPressed, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);

        String currentNormalized = appConfig != null
                ? normalizeTelegramChannelInput(appConfig.officialTelegramChannelUsername)
                : "";

        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(dialogBg);

        View handle = new View(activity);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), ColorUtils.setAlphaComponent(textGray, 90)));
        outer.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 8));

        TextView titleTv = new TextView(activity);
        titleTv.setText("Linked Telegram Channel");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(textBlack);
        titleTv.setPadding(dp(20), dp(4), dp(20), dp(4));
        outer.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView descTv = new TextView(activity);
        descTv.setText("Paste @username, https://t.me/<username>, or a private invite link (https://t.me/+<hash>). Leave empty to unlink.");
        descTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        descTv.setTextColor(textGray);
        descTv.setPadding(dp(20), 0, dp(20), dp(12));
        outer.addView(descTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        EditTextBoldCursor input = new EditTextBoldCursor(activity);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f);
        input.setTextColor(textBlack);
        input.setHintTextColor(textGray);
        input.setHint("@channel or https://t.me/+inviteHash");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setBackgroundDrawable(Theme.createEditTextDrawable(activity, false));
        input.setCursorColor(blue);
        input.setCursorSize(dp(20));
        input.setCursorWidth(1.5f);
        input.setText(currentNormalized);
        input.setSelection(input.getText() != null ? input.getText().length() : 0);
        outer.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 0, 20, 14));

        BottomSheet sheet = new BottomSheet.Builder(activity, true, rp)
                .setApplyTopPadding(false)
                .setCustomView(outer)
                .create();

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, LocaleController.getString(R.string.Cancel), false, rp);
        TextView saveBtn = new TextView(activity);
        saveBtn.setText(LocaleController.getString(R.string.Save));
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        saveBtn.setTypeface(AndroidUtilities.bold());
        saveBtn.setTextColor(btnText);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(10), btnBg, btnBgPressed));

        actions.addView(cancelBtn, LayoutHelper.createLinear(0, 46, 1f, 0, 0, 8, 0));
        actions.addView(saveBtn, LayoutHelper.createLinear(0, 46, 1f, 8, 0, 0, 0));
        outer.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 0, 20, 16));

        cancelBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(input);
            sheet.dismiss();
        });
        saveBtn.setOnClickListener(v -> {
            String raw = input.getText() != null ? input.getText().toString() : "";
            String normalized = normalizeTelegramChannelInput(raw);
            if (!isValidTelegramChannelInputOrEmpty(normalized)) {
                BulletinFactory bf = sheet.topBulletinContainer != null
                        ? BulletinFactory.of(sheet.topBulletinContainer, rp)
                        : BulletinFactory.of(EveAdminBroadcastsFragment.this);
                bf.createErrorBulletin("Enter a valid @username, t.me/<username>, or t.me/+<hash> invite link.").show();
                return;
            }
            AndroidUtilities.hideKeyboard(input);
            sheet.dismiss();
            saveTelegramChannelUsername(normalized);
        });

        sheet.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(input));
        showDialog(sheet);
    }

    private void saveTelegramChannelUsername(@NonNull String normalizedValue) {
        if (destroyed) return;
        JSONObject patch = new JSONObject();
        try {
            patch.put("officialTelegramChannelUsername", normalizedValue);
        } catch (Exception ignored) {
        }
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed) return;
                        if (data != null) {
                            appConfig = data;
                        }
                        updateSubtitle();
                        updateList();
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createSimpleBulletin(
                                        R.raw.contact_check,
                                        normalizedValue.isEmpty() ? "Telegram channel unlinked" : ("Linked " + normalizedValue))
                                .show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createErrorBulletin(message != null ? message : "Failed to save channel username.")
                                .show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.updateAppConfigPatch(token, patch)));
    }

    private void showChannelIdentityMenu(@Nullable View anchor) {
        if (destroyed || channelAvatarPicker == null) return;
        String currentEmoji = appConfig != null ? appConfig.announcementChannelAvatarEmoji : "";
        String currentUrl = appConfig != null ? appConfig.announcementChannelAvatarUrl : "";
        boolean hasAvatar = !TextUtils.isEmpty(currentUrl) || !TextUtils.isEmpty(currentEmoji);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentEmoji);

        View target = anchor != null ? anchor : listView;
        ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, target), listView, target, getResourceProvider());
        options.add(R.drawable.msg_edit, "Edit Channel Name", this::showEditChannelNameDialog);
        options.add(R.drawable.msg_photos, hasAvatar ? "Change Channel DP / Sticker" : "Upload Channel DP / Sticker",
                () -> channelAvatarPicker.open(hasAvatar));
        if (animSpec != null) {
            options.add(R.drawable.msg_emoji_activities,
                    animSpec.isAnimationEnabled() ? "Turn OFF Animated DP" : "Turn ON Animated DP",
                    () -> {
                        boolean nextEnabled = !animSpec.isAnimationEnabled();
                        String nextPlayback = nextEnabled
                                ? EveAnimatedEmojiHelper.PLAYBACK_LOOP
                                : EveAnimatedEmojiHelper.PLAYBACK_OFF;
                        saveChannelAvatarPlayback(EveAnimatedEmojiHelper.withAvatarPlaybackMode(currentEmoji, nextPlayback));
                    });
            if (animSpec.isAnimationEnabled()) {
                options.add(R.drawable.msg_recent,
                        "Playback Mode: " + EveAnimatedEmojiHelper.getPlaybackModeLabel(animSpec.playbackMode),
                        () -> EveAdminDialogUi.showAvatarPlaybackPickerDialog(this, currentEmoji, this::saveChannelAvatarPlayback));
            }
        }
        if (hasAvatar) {
            options.add(R.drawable.msg_delete, "Remove Channel DP", true, () -> showDialog(
                    new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                            .setTitle("Remove Channel DP")
                            .setMessage("Remove the custom avatar from Announcements?")
                            .setPositiveButton("Remove", (d, w) -> removeChannelAvatar())
                            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                            .makeRed(AlertDialog.BUTTON_POSITIVE)
                            .create()));
        }
        options.show();
    }

    private void saveChannelAvatarPlayback(@NonNull String nextDescriptor) {
        if (destroyed || TextUtils.isEmpty(nextDescriptor)) return;
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel updated) {
                        if (destroyed) return;
                        if (updated != null) {
                            appConfig = updated;
                        }
                        updateList();
                        EveAnimatedEmojiHelper.AnimatedAvatarSpec spec =
                                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(nextDescriptor);
                        String msg = spec != null && !spec.isAnimationEnabled()
                                ? "Channel DP animation turned OFF"
                                : ("Channel DP playback: " + EveAnimatedEmojiHelper.getPlaybackModeLabel(spec != null ? spec.playbackMode : null));
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, msg).show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createErrorBulletin(message != null ? message : "Failed to update animation setting.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.updateAnnouncementChannelAvatarEmoji(token, nextDescriptor, true)));
    }

    private void showEditChannelNameDialog() {
        Activity activity = getParentActivity();
        if (destroyed || activity == null) return;
        try {
            Theme.ResourcesProvider rp = getResourceProvider();
            String currentName = appConfig != null && !TextUtils.isEmpty(appConfig.announcementChannelName)
                    ? appConfig.announcementChannelName : "Announcements";

            EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(activity, "Edit Channel Name", rp);
            EditTextEmoji input = EveAnimatedEmojiHelper.createEditTextEmoji(
                    activity, host.root, this, "Channel display name", currentName, false, EditTextEmoji.STYLE_DIALOG, rp);
            host.formColumn.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
            TextView saveBtn = EveAdminDialogUi.makeSheetButton(activity, "Save", true, rp);
            actions.addView(cancelBtn, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 8, 0));
            actions.addView(saveBtn, LayoutHelper.createLinear(0, 48, 1f, 8, 0, 0, 0));
            host.formColumn.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            cancelBtn.setOnClickListener(v -> {
                input.hidePopup(false);
                input.closeKeyboard();
                host.sheet.dismiss();
            });
            saveBtn.setOnClickListener(v -> {
                String nextName = EveAnimatedEmojiHelper.encode(input.getText()).trim();
                if (nextName.isEmpty()) {
                    BulletinFactory bf = host.sheet.topBulletinContainer != null
                            ? BulletinFactory.of(host.sheet.topBulletinContainer, rp)
                            : BulletinFactory.of(EveAdminBroadcastsFragment.this);
                    bf.createErrorBulletin("Channel name cannot be empty.").show();
                    return;
                }
                input.hidePopup(false);
                input.closeKeyboard();
                host.sheet.dismiss();
                EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                        new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                            @Override
                            public void onSuccess(EveAdminModels.AppConfigModel data) {
                                if (destroyed) return;
                                if (data != null) appConfig = data;
                                updateList();
                                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                        .createSimpleBulletin(R.raw.contact_check, "Channel name updated").show();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                        .createErrorBulletin(message != null ? message : "Update failed.").show();
                            }
                        };
                repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.updateAnnouncementChannelName(token, nextName)));
            });

            host.sheet.setOnShowListener(d -> host.root.resumeEmojiFields());
            showDialog(host.sheet, d -> {
                host.root.pauseEmojiFields();
                host.root.destroyEmojiFields();
            });
        } catch (Throwable t) {
            FileLog.e("EveAdminBroadcastsFragment: showEditChannelNameDialog failed", t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open Channel Name editor.").show();
        }
    }

    private void uploadChannelAvatar(byte[] bytes, String mimeType, @Nullable String avatarEmojiDescriptor) {
        if (destroyed) return;
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed) return;
                        if (data != null) appConfig = data;
                        updateList();
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, "Channel avatar updated").show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createErrorBulletin(message != null ? message : "Avatar upload failed.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.uploadAnnouncementChannelAvatar(token, bytes, mimeType, avatarEmojiDescriptor)));
    }

    private void removeChannelAvatar() {
        if (destroyed) return;
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed) return;
                        if (data != null) appConfig = data;
                        updateList();
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createSimpleBulletin(R.raw.ic_delete, "Channel avatar removed").show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createErrorBulletin(message != null ? message : "Failed to remove avatar.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.deleteAnnouncementChannelAvatar(token)));
    }
}
