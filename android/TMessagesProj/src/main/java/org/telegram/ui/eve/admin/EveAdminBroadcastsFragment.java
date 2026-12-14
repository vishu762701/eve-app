package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DocumentObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Edge-to-Edge Broadcast History & Composer replacing AlertDialog broadcast lists.
 */
public class EveAdminBroadcastsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 2;
    private static final int MENU_ADD = 1;
    private static final int ACTION_BULK_DELETE = 10;

    private static final int ID_RETRY = 101;
    private static final int ID_CHANNEL_AVATAR = 102;
    private static final int ID_CHANNEL_NAME = 103;
    private static final int ID_STUDENT_QUIZZES = 104;
    private static final int ID_OFFICIAL_TG_CHANNEL = 105;
    private static final int ID_CHANNEL_ANIMATE_DP = 106;
    private static final int ID_CHANNEL_PLAYBACK_MODE = 107;
    private static final int ID_OPEN_ANNOUNCEMENTS_CHAT = 108;
    private static final int BASE_ITEM_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final boolean openComposerOnStart;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EveTelegramAvatarPicker channelAvatarPicker;
    private EveAdminModels.AppConfigModel appConfig;
    private List<EveAdminModels.BroadcastItem> broadcasts = Collections.emptyList();
    private final List<EveAdminModels.BroadcastItem> filteredBroadcasts = new ArrayList<>();
    private final HashSet<String> selectedIds = new HashSet<>();
    private String searchQuery = "";
    private boolean loading = true;
    private boolean forbidden = false;
    private boolean destroyed = false;
    private boolean composerOpened = false;
    private String errorText = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminBroadcastsFragment() {
        this(false);
    }

    public EveAdminBroadcastsFragment(boolean openComposerOnStart) {
        this.openComposerOnStart = openComposerOnStart;
    }

    public static boolean canSendBroadcasts(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    public static boolean canModerateQuizzes(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MODERATE_FEEDBACK,
                EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    private boolean canSendBroadcasts() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    private boolean canModerateQuizzes() {
        return EveAdminUiChrome.hasAnyCachedAdminRight(
                EveAdminModels.RIGHT_MODERATE_FEEDBACK,
                EveAdminModels.RIGHT_SEND_BROADCASTS);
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
    public boolean onBackPressed(boolean invoked) {
        if (simpleActionBar != null && simpleActionBar.isActionModeShowed()) {
            if (invoked) clearMultiSelect();
            return false;
        }
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) simpleActionBar.closeSearchField();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        List<EveAdminModels.BroadcastItem> cachedBroadcasts = repo.getCachedBroadcasts();
        if (cachedBroadcasts != null && !cachedBroadcasts.isEmpty()) {
            broadcasts = cachedBroadcasts;
            loading = false;
        }
        EveAdminModels.AppConfigModel cachedCfg = repo.getCachedAppConfig();
        if (cachedCfg != null) {
            appConfig = cachedCfg;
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
                "Broadcasts",
                broadcasts.isEmpty() ? "Loading..." : broadcasts.size() + " sent",
                false,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (simpleActionBar != null && simpleActionBar.isActionModeShowed()) {
                                clearMultiSelect();
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_ADD) {
                            if (canSendBroadcasts()) showBroadcastComposer();
                        } else if (id == ACTION_BULK_DELETE) {
                            if (canSendBroadcasts()) confirmBulkDeleteBroadcasts();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        applyFilter();

        final boolean allowSendBroadcasts = canSendBroadcasts();
        if (simpleActionBar != null) {
            if (allowSendBroadcasts) {
                SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
                actionMode.addItem(ACTION_BULK_DELETE, R.drawable.msg_delete, getResourceProvider());
            }
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            if (allowSendBroadcasts) {
                EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search broadcasts or sender", getResourceProvider(), q -> {
                    searchQuery = q;
                    applyFilter();
                });
                menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
            }
        }

        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        if (openComposerOnStart && !composerOpened && allowSendBroadcasts) {
            composerOpened = true;
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && getParentActivity() != null && canSendBroadcasts()) {
                    showBroadcastComposer();
                }
            }, 320);
        }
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

    private static final class BroadcastsBundle {
        final List<EveAdminModels.BroadcastItem> broadcasts;
        final EveAdminModels.AppConfigModel config;

        BroadcastsBundle(List<EveAdminModels.BroadcastItem> broadcasts, EveAdminModels.AppConfigModel config) {
            this.broadcasts = broadcasts != null ? broadcasts : Collections.emptyList();
            this.config = config;
        }
    }

    private void reload() {
        final boolean allowBroadcasts = canSendBroadcasts();
        loading = allowBroadcasts && broadcasts.isEmpty();
        forbidden = false;
        errorText = "";
        if (loading) {
            updateList();
        }
        if (!allowBroadcasts && !canModerateQuizzes()) {
            loading = false;
            forbidden = true;
            errorText = "Permission required: Send Broadcasts or Moderate Feedback.";
            updateSubtitle();
            updateList();
            if (chrome != null) {
                chrome.showErrorState("Permission Required", errorText, this::reload);
            }
            return;
        }
        if (!allowBroadcasts) {
            loading = false;
            broadcasts = Collections.emptyList();
            applyFilter();
            return;
        }

        EveAdminRepository.ResultCallback<BroadcastsBundle> cb =
                new EveAdminRepository.ResultCallback<BroadcastsBundle>() {
                    @Override
                    public void onSuccess(BroadcastsBundle data) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = false;
                        errorText = "";
                        autoSync.markSynced();
                        if (data != null) {
                            broadcasts = data.broadcasts;
                            if (data.config != null) {
                                appConfig = data.config;
                            }
                        }
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load broadcasts.";
                        EveErrorReporter.reportAsyncFailure("EveAdminBroadcastsFragment", "loadBroadcasts", errorText, httpStatus);
                        if (!broadcasts.isEmpty() || appConfig != null) {
                            BulletinFactory.of(EveAdminBroadcastsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                        if (chrome != null) {
                            if (!loading && broadcasts.isEmpty() && appConfig == null && !errorText.isEmpty() && !canModerateQuizzes()) {
                                chrome.showErrorState(
                                        forbidden ? "Permission Required" : "Couldn't Load Broadcasts",
                                        forbidden ? "Your admin role does not include permission to manage broadcasts." : errorText,
                                        EveAdminBroadcastsFragment.this::reload);
                            } else {
                                chrome.hideEmptyState();
                            }
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            List<EveAdminModels.BroadcastItem> bc = repo.fetchBroadcasts(token);
            EveAdminModels.AppConfigModel cfg = null;
            try {
                cfg = repo.fetchAppConfig(token);
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminBroadcastsFragment", "fetchAppConfig partial failure", t);
            }
            repo.postSuccess(cb, new BroadcastsBundle(bc, cfg));
        });
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (forbidden && broadcasts.isEmpty()) {
            simpleActionBar.setSubtitle("Permission required");
        } else if (!canSendBroadcasts() && canModerateQuizzes()) {
            simpleActionBar.setSubtitle("Student Quizzes");
        } else if (!errorText.isEmpty() && broadcasts.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else {
            simpleActionBar.setSubtitle(broadcasts.size() + " sent");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        boolean allowBroadcasts = canSendBroadcasts();
        boolean allowQuizzes = canModerateQuizzes();
        if (!loading && broadcasts.isEmpty() && appConfig == null && !errorText.isEmpty() && !allowQuizzes && chrome != null) {
            chrome.showErrorState(
                    forbidden ? "Permission Required" : "Couldn't Load Broadcasts",
                    errorText,
                    this::reload);
        } else if (chrome != null) {
            chrome.hideEmptyState();
        }
        EveAdminUiChrome.addTopSpace(items);

        if (allowBroadcasts || allowQuizzes) {
            items.add(UItem.asHeader(allowBroadcasts
                    ? "EVE Announcements Channel & Quizzes"
                    : "Student Quizzes & Moderation"));
            if (allowBroadcasts) {
                String tgChannel = appConfig != null ? appConfig.officialTelegramChannelUsername : "";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_OPEN_ANNOUNCEMENTS_CHAT,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_channel,
                        "Open Announcements Channel",
                        "Post, edit, pin, attach media & run polls in native ChatActivity (100% EVE Backend)",
                        "Open"));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_OFFICIAL_TG_CHANNEL,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_link,
                        "External Telegram Community Link",
                        TextUtils.isEmpty(tgChannel)
                                ? "Not linked — optional external @channel link"
                                : (tgChannel + " • External community link only"),
                        TextUtils.isEmpty(tgChannel) ? "Link" : "Edit"));
                String chName = appConfig != null && !TextUtils.isEmpty(appConfig.announcementChannelName)
                        ? appConfig.announcementChannelName : "Announcements";
                String chAvatar = appConfig != null ? appConfig.announcementChannelAvatarUrl : "";
                String chAvatarEmoji = appConfig != null ? appConfig.announcementChannelAvatarEmoji : "";
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        ID_CHANNEL_AVATAR,
                        "channel_identity",
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                "eve_announcements",
                                chName,
                                "Channel Avatar • Tap to set via Telegram Image Editor",
                                chAvatar,
                                chAvatarEmoji,
                                4,
                                "Photo",
                                EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
                EveAnimatedEmojiHelper.AnimatedAvatarSpec chAnimSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(chAvatarEmoji);
                if (chAnimSpec != null) {
                    items.add(UItem.asButtonCheck(
                            ID_CHANNEL_ANIMATE_DP,
                            "Animate DP",
                            EveAdminDialogUi.formatAnimateDpRowSubtitle(chAnimSpec))
                            .setChecked(chAnimSpec.isAnimationEnabled()));
                    if (chAnimSpec.isAnimationEnabled()) {
                        items.add(SettingsActivity.SettingCell.Factory.of(
                                ID_CHANNEL_PLAYBACK_MODE,
                                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                                R.drawable.msg_emoji_activities,
                                "Animation Playback",
                                "When students open Announcements",
                                EveAnimatedEmojiHelper.getPlaybackModeLabel(chAnimSpec.playbackMode)));
                    }
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_CHANNEL_NAME,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_edit,
                        "Channel Display Name",
                        EveAnimatedEmojiHelper.decode(chName, null),
                        "Edit"));
            }
            if (allowQuizzes) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_STUDENT_QUIZZES,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_list,
                        "Manage Student Quizzes",
                        "Create Telegram-style quizzes with answer key & explanation",
                        null));
            }
            items.add(UItem.asShadow(null));
        }

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    forbidden ? "Permission Required" : "Retry Loading Broadcasts",
                    errorText,
                    "Retry"));
        }

        if (!allowBroadcasts) {
            return;
        }

        if (loading && broadcasts.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("Broadcast History (" + filteredBroadcasts.size() + ")"));
        if (filteredBroadcasts.isEmpty()) {
            items.add(UItem.asShadow(forbidden
                    ? "Permission required to view broadcast history."
                    : (searchQuery.trim().isEmpty()
                        ? "No broadcasts sent yet. Tap + to deliver an announcement."
                        : "No broadcasts match \"" + searchQuery.trim() + "\".")));
            return;
        }

        for (int i = 0; i < filteredBroadcasts.size(); i++) {
            EveAdminModels.BroadcastItem b = filteredBroadcasts.get(i);
            boolean selected = selectedIds.contains(b.id);
            String rawTitle = !TextUtils.isEmpty(b.title)
                    ? b.title
                    : (!TextUtils.isEmpty(b.stickerDocId) ? "\u2728 Animated Sticker" : "Announcement");
            if (b.isScheduled()) {
                rawTitle = "[Scheduled] " + rawTitle;
            } else if (b.isCancelled()) {
                rawTitle = "[Cancelled] " + rawTitle;
            }
            if (selected) {
                rawTitle = "\u2713 " + rawTitle;
            }
            CharSequence decodedTitle = EveAnimatedEmojiHelper.decode(rawTitle, null);
            String previewRaw = !TextUtils.isEmpty(b.message)
                    ? b.message
                    : (!TextUtils.isEmpty(b.stickerEmoji) ? b.stickerEmoji + " Sticker" : "");
            if (!TextUtils.isEmpty(b.sentBy)) {
                previewRaw = previewRaw.isEmpty() ? b.sentBy : (previewRaw + " • " + b.sentBy);
            }
            if (b.isScheduled() && b.scheduledAt > 0) {
                String schedTag = "Send at " + EveAdminUiChrome.formatDateTime(b.scheduledAt);
                previewRaw = previewRaw.isEmpty() ? schedTag : (schedTag + " • " + previewRaw);
            }
            CharSequence decodedPreview = EveAnimatedEmojiHelper.decode(previewRaw, null);
            IconBackgroundColors rowBg = selected
                    ? IconBackgroundColors.GREEN
                    : (b.isScheduled()
                        ? IconBackgroundColors.ORANGE
                        : (b.isCancelled() ? IconBackgroundColors.RED : IconBackgroundColors.BLUE));
            String rightValue = selected
                    ? "Selected"
                    : (b.isScheduled()
                        ? "Scheduled"
                        : (b.isCancelled() ? "Cancelled" : EveAdminUiChrome.formatDate(b.sentAt)));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_ITEM_ID + i,
                    rowBg.top, rowBg.bottom,
                    selected ? R.drawable.ic_ab_done : (b.isScheduled() ? R.drawable.msg_recent : R.drawable.msg_send),
                    decodedTitle,
                    decodedPreview,
                    rightValue));
        }
    }

    private void applyFilter() {
        filteredBroadcasts.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.BroadcastItem b : broadcasts) {
            if (b == null) continue;
            String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title).toLowerCase(Locale.US);
            String plainMsg = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.message).toLowerCase(Locale.US);
            String sender = b.sentBy != null ? b.sentBy.toLowerCase(Locale.US) : "";
            if (q.isEmpty() || plainTitle.contains(q) || plainMsg.contains(q) || sender.contains(q)) {
                filteredBroadcasts.add(b);
            }
        }
        if (simpleActionBar != null && !canSendBroadcasts()) {
            simpleActionBar.setSubtitle(canModerateQuizzes() ? "Student Quizzes" : "Permission required");
        } else if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(q.isEmpty()
                    ? filteredBroadcasts.size() + " sent"
                    : filteredBroadcasts.size() + " matching");
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (destroyed || item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_OPEN_ANNOUNCEMENTS_CHAT) {
            if (!canSendBroadcasts()) return;
            org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().openAnnouncementsDestination(this);
            return;
        }
        if (item.id == ID_OFFICIAL_TG_CHANNEL) {
            if (!canSendBroadcasts()) return;
            showEditOfficialTelegramChannelDialog();
            return;
        }
        if (item.id == ID_CHANNEL_AVATAR) {
            if (!canSendBroadcasts()) return;
            try {
                boolean hasAvatar = appConfig != null && (!TextUtils.isEmpty(appConfig.announcementChannelAvatarUrl)
                        || !TextUtils.isEmpty(appConfig.announcementChannelAvatarEmoji));
                if (channelAvatarPicker != null) {
                    channelAvatarPicker.open(hasAvatar);
                }
            } catch (Throwable t) {
                FileLog.e("EveAdminBroadcastsFragment: avatar picker failed", t);
                BulletinFactory.of(this).createErrorBulletin("Unable to open photo editor.").show();
            }
            return;
        }
        if (item.id == ID_CHANNEL_ANIMATE_DP) {
            if (!canSendBroadcasts()) return;
            String curEmoji = appConfig != null ? appConfig.announcementChannelAvatarEmoji : "";
            EveAdminDialogUi.handleAnimateDpSplitRowClick(
                    this, curEmoji, view, x, this::saveChannelAvatarPlayback);
            return;
        }
        if (item.id == ID_CHANNEL_PLAYBACK_MODE) {
            if (!canSendBroadcasts()) return;
            String curEmoji = appConfig != null ? appConfig.announcementChannelAvatarEmoji : "";
            EveAdminDialogUi.showAvatarPlaybackPickerDialog(this, curEmoji, this::saveChannelAvatarPlayback);
            return;
        }
        if (item.id == ID_CHANNEL_NAME) {
            if (!canSendBroadcasts()) return;
            showEditChannelNameDialog();
            return;
        }
        if (item.id == ID_STUDENT_QUIZZES) {
            if (!canModerateQuizzes()) return;
            try {
                if (getParentActivity() != null && getParentLayout() != null) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminPollsFragment());
                }
            } catch (Throwable t) {
                FileLog.e("EveAdminBroadcastsFragment: open quizzes failed", t);
                BulletinFactory.of(this).createErrorBulletin("Unable to open Student Quizzes.").show();
            }
            return;
        }
        if (!canSendBroadcasts()) return;
        int idx = item.id - BASE_ITEM_ID;
        if (idx >= 0 && idx < filteredBroadcasts.size()) {
            EveAdminModels.BroadcastItem b = filteredBroadcasts.get(idx);
            if (!selectedIds.isEmpty()) {
                EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, b.id);
                updateList();
            } else if (b.isScheduled()) {
                showEditScheduledBroadcastDialog(b);
            } else {
                showBroadcastDetail(b);
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (!canSendBroadcasts() || item == null || view == null) return false;
        int idx = item.id - BASE_ITEM_ID;
        if (idx < 0 || idx >= filteredBroadcasts.size()) return false;
        EveAdminModels.BroadcastItem b = filteredBroadcasts.get(idx);
        if (!selectedIds.isEmpty()) {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, b.id);
            updateList();
            return true;
        }
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(R.drawable.msg_select, "Select Multiple", () -> {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, b.id);
            updateList();
        });
        if (b.isScheduled()) {
            options.add(R.drawable.msg_edit, "Edit Scheduled Broadcast", () -> showEditScheduledBroadcastDialog(b));
            options.add(R.drawable.msg_block, "Cancel Before Send", true, () -> confirmCancelScheduledBroadcast(b));
        } else {
            options.add(R.drawable.msg_openin, "View Details", () -> showBroadcastDetail(b));
        }
        options.add(R.drawable.msg_delete, "Delete Broadcast", true, () -> confirmDeleteBroadcast(b));
        options.show();
        return true;
    }

    private void clearMultiSelect() {
        selectedIds.clear();
        EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        updateList();
    }

    private void confirmBulkDeleteBroadcasts() {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Delete " + ids.size() + " Broadcasts?")
                .setMessage("Remove selected broadcast records? Audit log is recorded.")
                .setPositiveButton("Delete All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Deleted " + count + " broadcast(s)").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk delete failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.bulkDeleteBroadcasts(token, ids)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void confirmCancelScheduledBroadcast(EveAdminModels.BroadcastItem b) {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Cancel Scheduled Broadcast?")
                .setMessage("Cancel \"" + b.title + "\" before it delivers at " + EveAdminUiChrome.formatDateTime(b.scheduledAt) + "?")
                .setPositiveButton("Cancel Broadcast", (d, w) -> {
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.info, "Scheduled broadcast cancelled").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Cancel failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.cancelScheduledBroadcast(token, b.id);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void showEditScheduledBroadcastDialog(EveAdminModels.BroadcastItem b) {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(8), dp(20), dp(4));

        EditTextBoldCursor titleEt = new EditTextBoldCursor(act);
        titleEt.setHint("Title");
        titleEt.setText(b.title);
        titleEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        titleEt.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        layout.addView(titleEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        EditTextBoldCursor msgEt = new EditTextBoldCursor(act);
        msgEt.setHint("Message");
        msgEt.setText(b.message);
        msgEt.setMinLines(3);
        msgEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        msgEt.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        layout.addView(msgEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        long remainingMin = Math.max(5L, (b.scheduledAt - System.currentTimeMillis()) / 60_000L);
        EditTextBoldCursor delayEt = new EditTextBoldCursor(act);
        delayEt.setHint("Deliver in N minutes from now");
        delayEt.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        delayEt.setText(String.valueOf(remainingMin));
        delayEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        delayEt.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        layout.addView(delayEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(act, rp)
                .setTitle("Edit Scheduled Broadcast")
                .setView(layout)
                .setPositiveButton("Save Schedule", (d, w) -> {
                    String nextTitle = titleEt.getText() != null ? titleEt.getText().toString().trim() : b.title;
                    String nextMsg = msgEt.getText() != null ? msgEt.getText().toString().trim() : b.message;
                    long mins = remainingMin;
                    try {
                        mins = Math.max(1L, Long.parseLong(delayEt.getText().toString().trim()));
                    } catch (Exception ignored) {
                        // Invalid numeric entry falls back to remaining minutes.
                    }
                    final long nextAt = System.currentTimeMillis() + mins * 60_000L;
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Scheduled broadcast updated").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Update failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.updateScheduledBroadcast(token, b.id, nextTitle, nextMsg, nextAt);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        TextSettingsCell cancelBroadcastRow = new TextSettingsCell(act, rp);
        cancelBroadcastRow.setText("Cancel Scheduled Broadcast", false);
        cancelBroadcastRow.setTextColor(Theme.getColor(Theme.key_text_RedRegular, rp));
        cancelBroadcastRow.setBackground(Theme.getSelectorDrawable(false));
        AlertDialog[] editHolder = new AlertDialog[1];
        cancelBroadcastRow.setOnClickListener(v -> {
            if (editHolder[0] != null) editHolder[0].dismiss();
            confirmCancelScheduledBroadcast(b);
        });
        layout.addView(cancelBroadcastRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        AlertDialog editDialog = builder.create();
        editHolder[0] = editDialog;
        editDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(titleEt));
        showDialog(editDialog);
    }

    private void showEditOfficialTelegramChannelDialog() {
        Activity activity = getParentActivity();
        if (destroyed || activity == null) return;
        try {
            Theme.ResourcesProvider rp = getResourceProvider();

            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(22), dp(8), dp(22), dp(4));

            EditTextBoldCursor input = new EditTextBoldCursor(activity);
            input.setHint("@channel_username or https://t.me/...");
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
            input.setSingleLine(true);
            input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
            input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            String current = appConfig != null && appConfig.officialTelegramChannelUsername != null
                    ? appConfig.officialTelegramChannelUsername : "";
            input.setText(current);
            input.setSelection(input.getText() != null ? input.getText().length() : 0);
            box.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
            builder.setTitle("Official Telegram Channel");
            builder.setMessage("Enter @username or t.me link for your Telegram Announcements & Native Quizzes channel. Leave blank to use built-in EVE Announcements.");
            builder.setView(box);
            builder.setPositiveButton("Save", (d, w) -> {
                String nextChannel = input.getText() != null ? input.getText().toString().trim() : "";
                EveAdminModels.AppConfigModel baseCfg = appConfig != null ? appConfig : repo.getCachedAppConfig();
                EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                        new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                            @Override
                            public void onSuccess(EveAdminModels.AppConfigModel data) {
                                if (destroyed) return;
                                if (data != null) appConfig = data;
                                updateList();
                                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                        .createSimpleBulletin(
                                                R.raw.contact_check,
                                                data != null && !TextUtils.isEmpty(data.officialTelegramChannelUsername)
                                                        ? ("Linked " + data.officialTelegramChannelUsername)
                                                        : "Telegram Channel unlinked")
                                        .show();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                        .createErrorBulletin(message != null ? message : "Update failed.").show();
                            }
                        };
                repo.runWithAdminToken(cb, token -> {
                    EveAdminModels.AppConfigModel latest = baseCfg != null ? baseCfg : repo.fetchAppConfig(token);
                    int minVer = latest != null ? Math.max(1, latest.minSupportedVersionCode) : 1;
                    boolean maint = latest != null && latest.maintenanceMode;
                    String maintMsg = latest != null ? latest.maintenanceMessage : "";
                    String pubMode = latest != null && !TextUtils.isEmpty(latest.defaultPublishMode) ? latest.defaultPublishMode : "paused";
                    String supportUser = latest != null ? latest.officialTelegramSupportUsername : "";
                    String aiProv = "gemini";
                    String aiMod = latest != null ? latest.aiModel : "";
                    EveAdminModels.AppConfigModel updated = repo.updateAppConfig(
                            token, minVer, maint, maintMsg, pubMode, nextChannel, supportUser, aiProv, aiMod);
                    repo.postSuccess(cb, updated);
                });
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            AlertDialog channelDialog = builder.create();
            channelDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(input));
            showDialog(channelDialog);
        } catch (Throwable t) {
            FileLog.e("EveAdminBroadcastsFragment: showEditOfficialTelegramChannelDialog failed", t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open channel link dialog.").show();
        }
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

            host.sheet.setOnShowListener(d -> input.onResume());
            showDialog(host.sheet, d -> {
                input.onPause();
                input.onDestroy();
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

    private void showBroadcastComposer() {
        Activity activity = getParentActivity();
        if (destroyed || activity == null) return;
        try {
            Theme.ResourcesProvider rp = getResourceProvider();

            EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(activity, "Send Broadcast Notification", rp);

            EditTextEmoji titleInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                    activity, host.root, this, "Optional heading", "", false, EditTextEmoji.STYLE_DIALOG, rp);
            host.formColumn.addView(titleInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            EditTextEmoji msgInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                    activity, host.root, this, "Message, emoji, or pick a sticker", "", true, EditTextEmoji.STYLE_DIALOG, rp);
            msgInput.setAllowStickers(true);
            msgInput.setAllowSearch(true);
            host.formColumn.addView(msgInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            // Optional Animated Telegram Sticker attachment strip
            final TLRPC.Document[] pickedSticker = new TLRPC.Document[1];
            final String[] pickedStickerEmoji = new String[] { "" };

            LinearLayout stickerRow = new LinearLayout(activity);
            stickerRow.setOrientation(LinearLayout.HORIZONTAL);
            stickerRow.setGravity(Gravity.CENTER_VERTICAL);
            stickerRow.setPadding(dp(10), dp(8), dp(10), dp(8));
            stickerRow.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.08f)));

            BackupImageView stickerPreview = new BackupImageView(activity);
            stickerPreview.setAspectFit(true);
            stickerPreview.setVisibility(View.GONE);
            stickerRow.addView(stickerPreview, LayoutHelper.createLinear(44, 44, 0, 0, 10, 0));

            TextView stickerLabel = new TextView(activity);
            stickerLabel.setText("Attach Animated Sticker (Optional)");
            stickerLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            stickerLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
            stickerRow.addView(stickerLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView clearStickerBtn = new TextView(activity);
            clearStickerBtn.setText("Remove");
            clearStickerBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            clearStickerBtn.setTypeface(AndroidUtilities.bold());
            clearStickerBtn.setTextColor(Theme.getColor(Theme.key_text_RedRegular, rp));
            clearStickerBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
            clearStickerBtn.setVisibility(View.GONE);
            clearStickerBtn.setOnClickListener(v -> {
                pickedSticker[0] = null;
                pickedStickerEmoji[0] = "";
                stickerPreview.setVisibility(View.GONE);
                clearStickerBtn.setVisibility(View.GONE);
                stickerLabel.setText("Attach Animated Sticker (Optional)");
                stickerLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
            });
            stickerRow.addView(clearStickerBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            StickerPickCallback attachSticker = (doc, emoji) -> {
                if (doc == null) return;
                pickedSticker[0] = doc;
                pickedStickerEmoji[0] = emoji != null ? emoji : "";
                stickerPreview.setVisibility(View.VISIBLE);
                clearStickerBtn.setVisibility(View.VISIBLE);
                stickerLabel.setText("Animated sticker attached" + (!pickedStickerEmoji[0].isEmpty() ? " " + pickedStickerEmoji[0] : ""));
                stickerLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                try {
                    stickerPreview.getImageReceiver().setAllowStartAnimation(true);
                    stickerPreview.getImageReceiver().setAllowStartLottieAnimation(true);
                    stickerPreview.getImageReceiver().setAutoRepeat(1);
                    stickerPreview.setImage(
                            ImageLocation.getForDocument(doc),
                            "44_44",
                            DocumentObject.getSvgThumb(doc, Theme.key_windowBackgroundGray, 0.25f),
                            null);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminBroadcastsFragment", "stickerPreview image bind failed", t);
                }
            };

            msgInput.setStickerSelectedListener((sticker, query) -> {
                if (sticker == null) return;
                String stEmoji = MessageObject.findAnimatedEmojiEmoticon(sticker, "");
                attachSticker.onPicked(sticker, stEmoji);
                msgInput.hidePopup(true);
            });

            stickerRow.setOnClickListener(v -> openAnimatedStickerPicker(activity, rp, attachSticker));
            host.formColumn.addView(stickerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            // Optional Delivery Schedule Strip (Send Now / +15m / +1h / +6h / +24h)
            final long[] scheduleDelayMin = new long[] { 0L };
            final String[] schedLabels = new String[] { "Send Now", "+15 min", "+1 hour", "+6 hours", "+24 hours" };
            final long[] schedMins = new long[] { 0L, 15L, 60L, 360L, 1440L };
            TextView scheduleChipBtn = new TextView(activity);
            scheduleChipBtn.setText("Delivery: Send Now (tap to schedule)");
            scheduleChipBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            scheduleChipBtn.setTypeface(AndroidUtilities.bold());
            scheduleChipBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            scheduleChipBtn.setPadding(dp(12), dp(9), dp(12), dp(9));
            scheduleChipBtn.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp), 0.10f)));
            scheduleChipBtn.setOnClickListener(v -> EveAdminDialogUi.showIconActionSheet(
                    this,
                    "Schedule Broadcast Delivery",
                    schedLabels,
                    new int[] { R.drawable.msg_send, R.drawable.msg_recent, R.drawable.msg_recent, R.drawable.msg_calendar2, R.drawable.msg_calendar2 },
                    which -> {
                        if (which >= 0 && which < schedMins.length) {
                            scheduleDelayMin[0] = schedMins[which];
                            scheduleChipBtn.setText("Delivery: " + schedLabels[which] + " (tap to change)");
                        }
                    }));
            host.formColumn.addView(scheduleChipBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
            TextView sendBtn = EveAdminDialogUi.makeSheetButton(activity, "Send Broadcast", true, rp);
            actions.addView(cancelBtn, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 8, 0));
            actions.addView(sendBtn, LayoutHelper.createLinear(0, 48, 1f, 8, 0, 0, 0));
            host.formColumn.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            cancelBtn.setOnClickListener(v -> {
                titleInput.hidePopup(false);
                msgInput.hidePopup(false);
                titleInput.closeKeyboard();
                msgInput.closeKeyboard();
                host.sheet.dismiss();
            });
            sendBtn.setOnClickListener(v -> {
                try {
                    String title = EveAnimatedEmojiHelper.encode(titleInput.getText()).trim();
                    String msg = EveAnimatedEmojiHelper.encode(msgInput.getText()).trim();
                    if (title.isEmpty() && msg.isEmpty() && pickedSticker[0] == null) {
                        BulletinFactory bf = host.sheet.topBulletinContainer != null
                                ? BulletinFactory.of(host.sheet.topBulletinContainer, rp)
                                : BulletinFactory.of(EveAdminBroadcastsFragment.this);
                        bf.createErrorBulletin("Enter a message, emoji, or pick a sticker.").show();
                        return;
                    }
                    TLRPC.Document doc = pickedSticker[0];
                    String docId = doc != null ? String.valueOf(doc.id) : "";
                    String accessHash = doc != null ? String.valueOf(doc.access_hash) : "";
                    int dcId = doc != null ? Math.max(0, doc.dc_id) : 0;
                    String stEmoji = pickedStickerEmoji[0] != null ? pickedStickerEmoji[0] : "";
                    long scheduledAtMs = scheduleDelayMin[0] > 0L
                            ? System.currentTimeMillis() + scheduleDelayMin[0] * 60_000L
                            : 0L;

                    titleInput.hidePopup(false);
                    msgInput.hidePopup(false);
                    titleInput.closeKeyboard();
                    msgInput.closeKeyboard();
                    host.sheet.dismiss();

                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, scheduledAtMs > 0L ? "Broadcast scheduled" : "Broadcast delivered").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Send failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.sendBroadcast(token, title, msg, docId, accessHash, dcId, stEmoji, scheduledAtMs, false);
                        repo.postSuccess(cb, null);
                    });
                } catch (Throwable t) {
                    FileLog.e("EveAdminBroadcastsFragment: sendBroadcast click failed", t);
                    BulletinFactory.of(EveAdminBroadcastsFragment.this)
                            .createErrorBulletin("Unable to send broadcast.").show();
                }
            });

            host.sheet.setOnShowListener(d -> {
                titleInput.onResume();
                msgInput.onResume();
            });
            showDialog(host.sheet, d -> {
                titleInput.onPause();
                msgInput.onPause();
                titleInput.onDestroy();
                msgInput.onDestroy();
            });
        } catch (Throwable t) {
            FileLog.e("EveAdminBroadcastsFragment: showBroadcastComposer failed", t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open broadcast composer.").show();
        }
    }

    private interface StickerPickCallback {
        void onPicked(TLRPC.Document doc, String emoji);
    }

    private void openAnimatedStickerPicker(
            @NonNull Activity activity,
            @Nullable Theme.ResourcesProvider rp,
            @NonNull StickerPickCallback callback) {
        try {
            BottomSheet pickerSheet = new BottomSheet(activity, false, rp) {
                @Override
                protected void onCreate(android.os.Bundle savedInstanceState) {
                    super.onCreate(savedInstanceState);
                    if (containerView != null) {
                        setAllowNestedScroll(false);
                    }
                }
            };
            pickerSheet.setApplyTopPadding(false);
            pickerSheet.setApplyBottomPadding(false);
            pickerSheet.setCanDismissWithSwipe(false);

            FrameLayout container = new FrameLayout(activity) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int w = MeasureSpec.getSize(widthMeasureSpec);
                    int h = Math.max(dp(340), Math.round(AndroidUtilities.displaySize.y * 0.62f));
                    super.onMeasure(
                            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                }
            };
            EmojiView emojiView = new EmojiView(
                    this, true, true, false, activity, true, null, null, true, rp, false, false);
            emojiView.allowEmojisForNonPremium(true);
            emojiView.setAllowPremiumStickers(true);
            emojiView.setDelegate(new EmojiView.EmojiViewDelegate() {
                @Override
                public void onStickerSelected(
                        View view,
                        TLRPC.Document sticker,
                        String query,
                        Object parent,
                        MessageObject.SendAnimationData sendAnimationData,
                        boolean notify,
                        int scheduleDate,
                        int scheduleRepeatPeriod) {
                    if (sticker == null) return;
                    String emoji = MessageObject.findAnimatedEmojiEmoticon(sticker, "");
                    pickerSheet.dismiss();
                    callback.onPicked(sticker, emoji);
                }
            });
            container.addView(emojiView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            pickerSheet.setCustomView(container);
            showDialog(pickerSheet, d -> {
                try {
                    emojiView.onDestroy();
                } catch (Throwable ignored) {
                    // Sheet teardown cleanup must not interfere with dialog dismissal.
                }
            });
        } catch (Throwable t) {
            FileLog.e("EveAdminBroadcastsFragment: openAnimatedStickerPicker failed", t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open sticker picker.").show();
        }
    }

    private void showBroadcastDetail(EveAdminModels.BroadcastItem b) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String safeTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title);
        String bodyPlain = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.message);
        if (TextUtils.isEmpty(bodyPlain) && !TextUtils.isEmpty(b.stickerDocId)) {
            bodyPlain = (!TextUtils.isEmpty(b.stickerEmoji) ? b.stickerEmoji + " " : "") + "Animated Sticker";
        }
        String detail = bodyPlain
                + "\n\nSent by: " + (!TextUtils.isEmpty(b.sentBy) ? b.sentBy : "Admin")
                + "\nTime: " + EveAdminUiChrome.formatDateTime(b.sentAt);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(!TextUtils.isEmpty(safeTitle) ? safeTitle : "Announcement");
        builder.setMessage(detail);
        builder.setPositiveButton(LocaleController.getString(R.string.Close), null);
        builder.setNegativeButton(LocaleController.getString(R.string.Delete), (d, w) -> confirmDeleteBroadcast(b));
        AlertDialog detailDialog = builder.create();
        showDialog(detailDialog);
        detailDialog.makeRed(AlertDialog.BUTTON_NEGATIVE);
    }

    private void confirmDeleteBroadcast(EveAdminModels.BroadcastItem b) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String safeTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title);
        String targetLabel = !TextUtils.isEmpty(safeTitle) ? ("\"" + safeTitle + "\"") : "this announcement";
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle("Delete Broadcast");
        builder.setMessage("Remove " + targetLabel + " from broadcast history?");
        builder.setPositiveButton("Delete", (d, w) -> {
            final List<EveAdminModels.BroadcastItem> prev = new ArrayList<>(broadcasts);
            List<EveAdminModels.BroadcastItem> remaining = new ArrayList<>(broadcasts.size());
            for (EveAdminModels.BroadcastItem item : broadcasts) {
                if (!b.id.equals(item.id)) remaining.add(item);
            }
            EveAdminUiChrome.runWithUndo(
                    this,
                    "Broadcast deleted",
                    () -> {
                        broadcasts = remaining;
                        applyFilter();
                    },
                    () -> {
                        if (destroyed) return;
                        broadcasts = prev;
                        applyFilter();
                    },
                    () -> {
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override public void onSuccess(Void data) { if (!destroyed) reload(); }
                            @Override public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                broadcasts = prev;
                                applyFilter();
                                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                        .createErrorBulletin(message != null ? message : "Delete failed.").show();
                            }
                        };
                        repo.runWithAdminToken(cb, token -> {
                            repo.deleteBroadcast(token, b.id);
                            repo.postSuccess(cb, null);
                        });
                    });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
