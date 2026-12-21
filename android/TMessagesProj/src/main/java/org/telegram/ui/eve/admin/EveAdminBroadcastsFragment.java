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

import org.telegram.ui.eve.polls.EvePollModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-native Announcements & Quizzes Management Hub (Unified Channel Header, Posts/Quizzes/Scheduled Tabs).
 */
public class EveAdminBroadcastsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 2;
    private static final int MENU_ADD = 1;
    private static final int ACTION_BULK_DELETE = 10;

    private static final int TAB_POSTS = 0;
    private static final int TAB_QUIZZES = 1;
    private static final int TAB_SCHEDULED = 2;

    private static final int ID_RETRY = 101;
    private static final int ID_CHANNEL_HEADER = 102;
    private static final int ID_NEW_QUIZ = 104;
    private static final int BASE_ITEM_ID = 1000;
    private static final int BASE_QUIZ_ID = 5000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final boolean openComposerOnStart;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EveTelegramAvatarPicker channelAvatarPicker;
    private EveAdminModels.AppConfigModel appConfig;
    private List<EveAdminModels.BroadcastItem> broadcasts = Collections.emptyList();
    private List<EveAdminModels.PollItem> polls = Collections.emptyList();
    private final List<EveAdminModels.BroadcastItem> filteredBroadcasts = new ArrayList<>();
    private final List<EveAdminModels.PollItem> filteredPolls = new ArrayList<>();
    private final HashSet<String> selectedIds = new HashSet<>();
    private final HashSet<String> expandedQuizIds = new HashSet<>();
    @Nullable private EveAdminUiChrome.PagerTabs pagerTabs;
    private int activeTab = TAB_POSTS;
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
        List<EveAdminModels.PollItem> cachedPolls = repo.getCachedPolls();
        if (cachedPolls != null && !cachedPolls.isEmpty()) {
            polls = cachedPolls;
            loading = false;
        }
        EveAdminModels.AppConfigModel cachedCfg = repo.getCachedAppConfig();
        if (cachedCfg != null) {
            appConfig = cachedCfg;
            loading = false;
        }
        if (repo.hasCachedBroadcastsSnapshot() || repo.hasCachedPollsSnapshot()) {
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
                            if (activeTab == TAB_QUIZZES && canModerateQuizzes()) {
                                openCreateQuiz();
                            } else if (canSendBroadcasts()) {
                                showBroadcastComposer();
                            }
                        } else if (id == ACTION_BULK_DELETE) {
                            if (canSendBroadcasts()) confirmBulkDeleteBroadcasts();
                        }
                    }
                },
                () -> {
                    if (pagerTabs != null) {
                        pagerTabs.updateColors();
                    }
                }
        );
        if (!canSendBroadcasts() && canModerateQuizzes()) {
            activeTab = TAB_QUIZZES;
        }
        pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                this,
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                false,
                Theme.key_windowBackgroundWhite,
                buildTabLabels(),
                activeTab,
                this::fillTabItems,
                (tabIdx, item, view, pos, x, y) -> {
                    activeTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    onClick(item, view, pos, x, y);
                },
                (tabIdx, item, view, pos, x, y) -> {
                    activeTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    return onLongClick(item, view, pos, x, y);
                },
                tabIdx -> {
                    if (tabIdx == null || tabIdx < TAB_POSTS || tabIdx > TAB_SCHEDULED) return;
                    if (activeTab != tabIdx) {
                        activeTab = tabIdx;
                        clearMultiSelect();
                        applyFilter();
                    }
                    listView = pagerTabs.getActiveListView();
                }
        );
        listView = pagerTabs.getActiveListView();
        applyFilter();

        final boolean allowSendBroadcasts = canSendBroadcasts();
        final boolean allowQuizzes = canModerateQuizzes();
        if (simpleActionBar != null) {
            if (allowSendBroadcasts) {
                SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
                actionMode.addItem(ACTION_BULK_DELETE, R.drawable.msg_delete, getResourceProvider());
            }
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            if (allowSendBroadcasts || allowQuizzes) {
                EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search announcements or quizzes", getResourceProvider(), q -> {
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
        final List<EveAdminModels.PollItem> polls;
        final EveAdminModels.AppConfigModel config;

        BroadcastsBundle(
                List<EveAdminModels.BroadcastItem> broadcasts,
                List<EveAdminModels.PollItem> polls,
                EveAdminModels.AppConfigModel config) {
            this.broadcasts = broadcasts != null ? broadcasts : Collections.emptyList();
            this.polls = polls != null ? polls : Collections.emptyList();
            this.config = config;
        }
    }

    private void reload() {
        final boolean allowBroadcasts = canSendBroadcasts();
        final boolean allowQuizzes = canModerateQuizzes();
        final boolean hasKnownCache = !broadcasts.isEmpty()
                || !polls.isEmpty()
                || appConfig != null
                || repo.hasCachedBroadcastsSnapshot()
                || repo.hasCachedPollsSnapshot();
        loading = !hasKnownCache && (allowBroadcasts || allowQuizzes);
        forbidden = false;
        errorText = "";
        if (loading) {
            updateList();
        }
        if (!allowBroadcasts && !allowQuizzes) {
            loading = false;
            forbidden = true;
            errorText = "Permission required: Send Announcements or Moderate Feedback.";
            updateSubtitle();
            updateList();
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
                            polls = data.polls;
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
                        errorText = message != null ? message : "Unable to load announcements.";
                        EveErrorReporter.reportAsyncFailure("EveAdminBroadcastsFragment", "loadBroadcasts", errorText, httpStatus);
                        if (!broadcasts.isEmpty() || !polls.isEmpty() || appConfig != null) {
                            BulletinFactory.of(EveAdminBroadcastsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(2);
            final java.util.concurrent.atomic.AtomicReference<List<EveAdminModels.PollItem>> pollsRef =
                    new java.util.concurrent.atomic.AtomicReference<>(Collections.emptyList());
            final java.util.concurrent.atomic.AtomicReference<EveAdminModels.AppConfigModel> cfgRef =
                    new java.util.concurrent.atomic.AtomicReference<>(null);
            if (allowQuizzes) {
                new Thread(() -> {
                    try {
                        pollsRef.set(repo.fetchPolls(token));
                    } catch (Throwable t) {
                        EveErrorReporter.report("EveAdminBroadcastsFragment", "fetchPolls partial failure", t);
                    } finally {
                        latch.countDown();
                    }
                }, "eve-bc-polls").start();
            } else {
                latch.countDown();
            }
            if (allowBroadcasts) {
                new Thread(() -> {
                    try {
                        cfgRef.set(repo.fetchAppConfig(token));
                    } catch (Throwable t) {
                        EveErrorReporter.report("EveAdminBroadcastsFragment", "fetchAppConfig partial failure", t);
                    } finally {
                        latch.countDown();
                    }
                }, "eve-bc-cfg").start();
            } else {
                latch.countDown();
            }
            List<EveAdminModels.BroadcastItem> bc = allowBroadcasts ? repo.fetchBroadcasts(token) : Collections.emptyList();
            try {
                latch.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            repo.postSuccess(cb, new BroadcastsBundle(bc, pollsRef.get(), cfgRef.get()));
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

    private String[] buildTabLabels() {
        int sentCount = 0;
        int schedCount = 0;
        for (EveAdminModels.BroadcastItem b : broadcasts) {
            if (b == null) continue;
            if (b.isScheduled()) schedCount++;
            else if (!b.isCancelled()) sentCount++;
        }
        return new String[] {
                "Posts" + (sentCount > 0 ? " (" + sentCount + ")" : ""),
                "Quizzes" + (!polls.isEmpty() ? " (" + polls.size() + ")" : ""),
                "Scheduled" + (schedCount > 0 ? " (" + schedCount + ")" : "")
        };
    }

    private List<EveAdminModels.BroadcastItem> getBroadcastsForTab(int tabIdx) {
        List<EveAdminModels.BroadcastItem> out = new ArrayList<>();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.BroadcastItem b : broadcasts) {
            if (b == null) continue;
            if (tabIdx == TAB_SCHEDULED && !b.isScheduled()) continue;
            if (tabIdx == TAB_POSTS && b.isScheduled()) continue;
            String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title).toLowerCase(Locale.US);
            String plainMsg = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.message).toLowerCase(Locale.US);
            String sender = b.sentBy != null ? b.sentBy.toLowerCase(Locale.US) : "";
            if (q.isEmpty() || plainTitle.contains(q) || plainMsg.contains(q) || sender.contains(q)) {
                out.add(b);
            }
        }
        return out;
    }

    private void updateList() {
        if (pagerTabs != null) {
            listView = pagerTabs.getActiveListView();
            pagerTabs.setTabs(buildTabLabels(), activeTab);
            pagerTabs.updateAll(EveAdminUiChrome.shouldAnimateListUpdates(this));
            updateEmptyStates();
        }
    }

    private void updateEmptyStates() {
        if (pagerTabs == null) return;
        boolean allowBroadcasts = canSendBroadcasts();
        boolean allowQuizzes = canModerateQuizzes();
        for (int tab = TAB_POSTS; tab <= TAB_SCHEDULED; tab++) {
            if (!loading && broadcasts.isEmpty() && polls.isEmpty() && appConfig == null && !errorText.isEmpty()) {
                pagerTabs.showEmptyState(tab,
                        forbidden ? "Permission Required" : "Couldn't Load Announcements",
                        errorText,
                        org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        "Retry",
                        this::reload);
                continue;
            }
            if (loading && broadcasts.isEmpty() && polls.isEmpty()) {
                pagerTabs.hideEmptyState(tab);
                continue;
            }
            if (tab == TAB_QUIZZES) {
                if (!allowQuizzes) {
                    pagerTabs.showEmptyState(tab, "Permission Required",
                            "Your admin role cannot manage quizzes.",
                            org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS, null, null);
                } else if (filteredPolls.isEmpty()) {
                    pagerTabs.showEmptyState(tab,
                            searchQuery.trim().isEmpty() ? "No Quizzes Yet" : "No Matching Quizzes",
                            searchQuery.trim().isEmpty()
                                    ? "Tap + above to publish a Telegram-style quiz."
                                    : "No quizzes match \"" + searchQuery.trim() + "\".",
                            searchQuery.trim().isEmpty()
                                    ? org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS
                                    : org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_SEARCH,
                            searchQuery.trim().isEmpty() ? "New Quiz" : null,
                            searchQuery.trim().isEmpty() ? this::openCreateQuiz : null);
                } else {
                    pagerTabs.hideEmptyState(tab);
                }
            } else {
                if (!allowBroadcasts) {
                    pagerTabs.showEmptyState(tab, "Permission Required",
                            "Your admin role cannot manage announcements.",
                            org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS, null, null);
                } else if (getBroadcastsForTab(tab).isEmpty()) {
                    pagerTabs.showEmptyState(tab,
                            tab == TAB_SCHEDULED ? "No Scheduled Posts" : "No Posts Sent Yet",
                            searchQuery.trim().isEmpty()
                                    ? (tab == TAB_SCHEDULED
                                            ? "Scheduled announcements will appear here."
                                            : "Tap + above to publish your first announcement.")
                                    : "No announcements match \"" + searchQuery.trim() + "\".",
                            searchQuery.trim().isEmpty()
                                    ? org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS
                                    : org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_SEARCH,
                            null,
                            null);
                } else {
                    pagerTabs.hideEmptyState(tab);
                }
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillTabItems(activeTab, items, adapter);
    }

    private void fillTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        boolean allowBroadcasts = canSendBroadcasts();
        boolean allowQuizzes = canModerateQuizzes();
        items.add(UItem.asSpace(dp(8)));

        if (allowBroadcasts && tabIndex == TAB_POSTS) {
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
                profileSub.append(" • ");
            }
            profileSub.append("Tap to edit Channel DP, Name & Animation");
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
        }

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    forbidden ? "Permission Required" : "Retry Loading Announcements",
                    errorText,
                    "Retry"));
        }

        if (loading && broadcasts.isEmpty() && polls.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (tabIndex == TAB_QUIZZES && allowQuizzes) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_NEW_QUIZ,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_add,
                    "New Quiz",
                    "Create Telegram-style quiz in Announcements (500-char explanation)",
                    null));
            if (filteredPolls.isEmpty()) {
                return;
            }
            items.add(UItem.asHeader("Quizzes (" + filteredPolls.size() + ")"));
            for (int i = 0; i < filteredPolls.size(); i++) {
                EveAdminModels.PollItem p = filteredPolls.get(i);
                EvePollModel model = EvePollModel.fromAdminItem(p);
                CharSequence qTitle = EveAnimatedEmojiHelper.decode(model.question, null);
                String statusLabel = model.active ? "Active" : "Closed";
                StringBuilder sub = new StringBuilder();
                sub.append(model.isQuiz ? "Quiz" : "Poll")
                        .append(" • ")
                        .append(model.totalVotes)
                        .append(" vote(s)");
                if (model.isQuiz && model.accuracyPercent >= 0) {
                    sub.append(" • ").append(model.accuracyPercent).append("% accuracy");
                }
                if (!"All Users".equalsIgnoreCase(model.targetCategory)) {
                    sub.append(" • ").append(model.targetCategory);
                }
                if (model.isSilent) {
                    sub.append(" • Silent");
                }
                if (model.isQuiz && !TextUtils.isEmpty(model.explanation)) {
                    String plainExp = EveAnimatedEmojiHelper.stripMarkupToPlainText(model.explanation);
                    boolean expanded = expandedQuizIds.contains(model.id);
                    if (plainExp.length() > 180 && !expanded) {
                        sub.append("\n").append(plainExp.substring(0, 180).trim()).append("... [More]");
                    } else {
                        sub.append("\n").append(plainExp);
                    }
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_QUIZ_ID + i,
                        model.active ? IconBackgroundColors.PURPLE.top : IconBackgroundColors.GRAY.top,
                        model.active ? IconBackgroundColors.PURPLE.bottom : IconBackgroundColors.GRAY.bottom,
                        model.isQuiz ? R.drawable.msg_list : R.drawable.msg_pollstop,
                        qTitle,
                        sub.toString(),
                        statusLabel));
            }
            items.add(UItem.asShadow("Tap any quiz to view results, expand explanation, toggle status, or delete."));
            return;
        }

        if (!allowBroadcasts) {
            return;
        }

        List<EveAdminModels.BroadcastItem> tabBroadcasts =
                (tabIndex == activeTab) ? filteredBroadcasts : getBroadcastsForTab(tabIndex);
        if (tabBroadcasts.isEmpty()) {
            return;
        }
        String tabHeader = tabIndex == TAB_SCHEDULED ? "Scheduled (" + tabBroadcasts.size() + ")" : "Posts (" + tabBroadcasts.size() + ")";
        items.add(UItem.asHeader(tabHeader));

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < tabBroadcasts.size(); i++) {
            EveAdminModels.BroadcastItem b = tabBroadcasts.get(i);
            boolean selected = selectedIds.contains(b.id);
            boolean activePinned = b.isPinned && (b.pinnedUntil <= 0L || b.pinnedUntil > nowMs);
            String rawTitle = !TextUtils.isEmpty(b.title)
                    ? b.title
                    : (!TextUtils.isEmpty(b.stickerDocId) ? "\u2728 Animated Sticker" : "Announcement");
            if (activePinned) {
                rawTitle = "\uD83D\uDCCC " + rawTitle;
            }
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
            if (!"All Users".equalsIgnoreCase(b.targetCategory) && !b.targetCategory.isEmpty()) {
                String audLabel = "Specific Exam".equalsIgnoreCase(b.targetCategory) ? "Specific Exam" : b.targetCategory;
                previewRaw = previewRaw.isEmpty() ? audLabel : (audLabel + " • " + previewRaw);
            }
            if (b.isSilent) {
                previewRaw = previewRaw.isEmpty() ? "Silent" : ("Silent • " + previewRaw);
            }
            if (activePinned && b.pinnedUntil > nowMs) {
                String pinUntilStr = "Pinned until " + EveAdminUiChrome.formatDateTime(b.pinnedUntil);
                previewRaw = previewRaw.isEmpty() ? pinUntilStr : (pinUntilStr + " • " + previewRaw);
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
                        : (b.isCancelled() ? IconBackgroundColors.RED : (activePinned ? IconBackgroundColors.PURPLE : IconBackgroundColors.BLUE)));
            String rightValue = selected
                    ? "Selected"
                    : (activePinned
                        ? "Pinned"
                        : (b.isScheduled()
                            ? "Scheduled"
                            : (b.isCancelled() ? "Cancelled" : EveAdminUiChrome.formatDate(b.sentAt))));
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
        filteredPolls.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.BroadcastItem b : broadcasts) {
            if (b == null) continue;
            if (activeTab == TAB_SCHEDULED && !b.isScheduled()) continue;
            if (activeTab == TAB_POSTS && b.isScheduled()) continue;
            String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title).toLowerCase(Locale.US);
            String plainMsg = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.message).toLowerCase(Locale.US);
            String sender = b.sentBy != null ? b.sentBy.toLowerCase(Locale.US) : "";
            if (q.isEmpty() || plainTitle.contains(q) || plainMsg.contains(q) || sender.contains(q)) {
                filteredBroadcasts.add(b);
            }
        }
        for (EveAdminModels.PollItem p : polls) {
            if (p == null) continue;
            String plainQ = EveAnimatedEmojiHelper.stripMarkupToPlainText(p.question).toLowerCase(Locale.US);
            if (q.isEmpty() || plainQ.contains(q)) {
                filteredPolls.add(p);
            }
        }
        if (simpleActionBar != null) {
            if (activeTab == TAB_QUIZZES) {
                simpleActionBar.setSubtitle(filteredPolls.size() + " quizzes");
            } else if (activeTab == TAB_SCHEDULED) {
                simpleActionBar.setSubtitle(filteredBroadcasts.size() + " scheduled");
            } else {
                simpleActionBar.setSubtitle(q.isEmpty()
                        ? filteredBroadcasts.size() + " posts"
                        : filteredBroadcasts.size() + " matching");
            }
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void openCreateQuiz() {
        EveAdminUiChrome.safePresentFragment(this, new EveAdminPollCreateFragment(this::reload));
    }

    private void showChannelHeaderActions(View view, float x) {
        if (!canSendBroadcasts() || view == null) return;
        String chAvatarEmoji = appConfig != null ? appConfig.announcementChannelAvatarEmoji : "";
        boolean hasAvatar = appConfig != null && (!TextUtils.isEmpty(appConfig.announcementChannelAvatarUrl)
                || !TextUtils.isEmpty(chAvatarEmoji));
        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(chAvatarEmoji);
        ItemOptions opts = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
        opts.add(R.drawable.msg_edit, "Edit Channel Name", this::showEditChannelNameDialog);
        opts.add(R.drawable.msg_photos, "Change Channel DP / Sticker", () -> {
            if (channelAvatarPicker != null) {
                channelAvatarPicker.open(hasAvatar);
            }
        });
        if (animSpec != null) {
            opts.add(R.drawable.msg_emoji_activities,
                    animSpec.isAnimationEnabled() ? "Turn OFF Animated DP" : "Turn ON Animated DP",
                    () -> {
                        boolean nextEnabled = !animSpec.isAnimationEnabled();
                        String nextPlayback = nextEnabled ? EveAnimatedEmojiHelper.PLAYBACK_LOOP : EveAnimatedEmojiHelper.PLAYBACK_OFF;
                        saveChannelAvatarPlayback(EveAnimatedEmojiHelper.withAvatarPlaybackMode(chAvatarEmoji, nextPlayback));
                    });
            if (animSpec.isAnimationEnabled()) {
                opts.add(R.drawable.msg_recent,
                        "Playback Mode: " + EveAnimatedEmojiHelper.getPlaybackModeLabel(animSpec.playbackMode),
                        () -> EveAdminDialogUi.showAvatarPlaybackPickerDialog(this, chAvatarEmoji, this::saveChannelAvatarPlayback));
            }
        }
        opts.show();
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (destroyed || item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_CHANNEL_HEADER) {
            showChannelHeaderActions(view, x);
            return;
        }
        if (item.id == ID_NEW_QUIZ) {
            if (canModerateQuizzes()) {
                openCreateQuiz();
            }
            return;
        }
        if (item.id >= BASE_QUIZ_ID && item.id < BASE_QUIZ_ID + filteredPolls.size()) {
            if (!canModerateQuizzes() || view == null) return;
            EveAdminModels.PollItem p = filteredPolls.get(item.id - BASE_QUIZ_ID);
            EvePollModel poll = EvePollModel.fromAdminItem(p);
            String plainExp = EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.explanation);
            ItemOptions opts = EveAdminUiChrome.applyRoundedPopupScrim(
                    ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
            opts.add(R.drawable.msg_stats, "View Results", () -> showQuizResultsDialog(poll));
            if (poll.isQuiz && plainExp.length() > 180) {
                boolean expanded = expandedQuizIds.contains(poll.id);
                opts.add(R.drawable.msg_info, expanded ? "Collapse Explanation" : "Expand Explanation", () -> {
                    if (expanded) expandedQuizIds.remove(poll.id);
                    else expandedQuizIds.add(poll.id);
                    updateList();
                });
            }
            opts.add(poll.active ? R.drawable.msg_block : R.drawable.msg_text_check,
                    poll.active ? "Close Quiz" : "Reopen Quiz",
                    () -> toggleQuizStatus(poll));
            opts.add(R.drawable.msg_delete, "Delete Quiz", true, () -> confirmDeleteQuiz(poll));
            opts.show();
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
            } else if (view != null) {
                boolean activePinned = b.isPinned && (b.pinnedUntil <= 0L || b.pinnedUntil > System.currentTimeMillis());
                ItemOptions opts = EveAdminUiChrome.applyRoundedPopupScrim(
                        ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
                opts.add(R.drawable.msg_openin, "View Details", () -> showBroadcastDetail(b));
                opts.add(R.drawable.msg_pin, activePinned ? "Unpin / Change Expiry" : "Pin to Top...", () -> showPinExpirySheet(b, activePinned));
                opts.add(R.drawable.msg_delete, "Delete Announcement", true, () -> confirmDeleteBroadcast(b));
                opts.show();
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
        ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
        options.add(R.drawable.msg_select, "Select Multiple", () -> {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, b.id);
            updateList();
        });
        if (b.isScheduled()) {
            options.add(R.drawable.msg_edit, "Edit Scheduled Announcement", () -> showEditScheduledBroadcastDialog(b));
            options.add(R.drawable.msg_block, "Cancel Before Send", true, () -> confirmCancelScheduledBroadcast(b));
        } else {
            options.add(R.drawable.msg_openin, "View Details", () -> showBroadcastDetail(b));
        }
        options.add(R.drawable.msg_delete, "Delete Announcement", true, () -> confirmDeleteBroadcast(b));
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
                .setTitle("Delete " + ids.size() + " Announcements?")
                .setMessage("Remove selected announcement records? Audit log is recorded.")
                .setPositiveButton("Delete All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Deleted " + count + " announcement(s)").show();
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
                .setTitle("Cancel Scheduled Announcement?")
                .setMessage("Cancel \"" + b.title + "\" before it delivers at " + EveAdminUiChrome.formatDateTime(b.scheduledAt) + "?")
                .setPositiveButton("Cancel Announcement", (d, w) -> {
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.info, "Scheduled announcement cancelled").show();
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
                .setTitle("Edit Scheduled Announcement")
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
                                    .createSimpleBulletin(R.raw.contact_check, "Scheduled announcement updated").show();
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
        cancelBroadcastRow.setText("Cancel Scheduled Announcement", false);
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

    private void showBroadcastComposer() {
        Activity activity = getParentActivity();
        if (destroyed || activity == null) return;
        try {
            Theme.ResourcesProvider rp = getResourceProvider();

            EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(activity, "New Announcement", rp);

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
                    "Schedule Announcement Delivery",
                    schedLabels,
                    new int[] { R.drawable.msg_send, R.drawable.msg_recent, R.drawable.msg_recent, R.drawable.msg_calendar2, R.drawable.msg_calendar2 },
                    which -> {
                        if (which >= 0 && which < schedMins.length) {
                            scheduleDelayMin[0] = schedMins[which];
                            scheduleChipBtn.setText("Delivery: " + schedLabels[which] + " (tap to change)");
                        }
                    }));
            host.formColumn.addView(scheduleChipBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            // Server-Enforced Audience Targeting Strip (All Students / Free Only / Premium Only / Specific Exam)
            final String[] pickedTargetCat = new String[] { "All Users" };
            final String[] pickedTargetExamId = new String[] { "" };
            TextView audienceChipBtn = new TextView(activity);
            audienceChipBtn.setText("Audience: All Students (tap to filter)");
            audienceChipBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            audienceChipBtn.setTypeface(AndroidUtilities.bold());
            audienceChipBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            audienceChipBtn.setPadding(dp(12), dp(9), dp(12), dp(9));
            audienceChipBtn.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.10f)));
            audienceChipBtn.setOnClickListener(v -> EveAdminDialogUi.showIconActionSheet(
                    this,
                    "Target Audience",
                    new String[] { "All Students", "Free Only", "Premium Only", "Specific Exam..." },
                    new int[] { R.drawable.msg_groups, R.drawable.msg_contact, R.drawable.msg_fave, R.drawable.msg_folders },
                    which -> {
                        if (which == 0) {
                            pickedTargetCat[0] = "All Users";
                            pickedTargetExamId[0] = "";
                            audienceChipBtn.setText("Audience: All Students");
                        } else if (which == 1) {
                            pickedTargetCat[0] = "Free Only";
                            pickedTargetExamId[0] = "";
                            audienceChipBtn.setText("Audience: Free Only");
                        } else if (which == 2) {
                            pickedTargetCat[0] = "Premium Only";
                            pickedTargetExamId[0] = "";
                            audienceChipBtn.setText("Audience: Premium Only");
                        } else if (which == 3) {
                            pickTargetExamForComposer((exId, exName) -> {
                                pickedTargetCat[0] = "Specific Exam";
                                pickedTargetExamId[0] = exId;
                                audienceChipBtn.setText("Audience: " + exName);
                            });
                        }
                    }));
            host.formColumn.addView(audienceChipBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            // Telegram Push / Silent + Pin-to-Top Expiry Row
            final boolean[] pickedSilent = new boolean[] { false };
            final long[] pickedPinHours = new long[] { -1L }; // -1 = not pinned, 0 = no expiry
            LinearLayout optsRow = new LinearLayout(activity);
            optsRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView silentToggleBtn = new TextView(activity);
            silentToggleBtn.setText("Push Alert: ON");
            silentToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            silentToggleBtn.setTypeface(AndroidUtilities.bold());
            silentToggleBtn.setGravity(Gravity.CENTER);
            silentToggleBtn.setPadding(dp(10), dp(9), dp(10), dp(9));
            silentToggleBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            silentToggleBtn.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp), 0.10f)));
            silentToggleBtn.setOnClickListener(v -> {
                pickedSilent[0] = !pickedSilent[0];
                silentToggleBtn.setText(pickedSilent[0] ? "Silent Mode (No Push)" : "Push Alert: ON");
            });

            TextView pinChipBtn = new TextView(activity);
            pinChipBtn.setText("Pin: Off");
            pinChipBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            pinChipBtn.setTypeface(AndroidUtilities.bold());
            pinChipBtn.setGravity(Gravity.CENTER);
            pinChipBtn.setPadding(dp(10), dp(9), dp(10), dp(9));
            pinChipBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            pinChipBtn.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.10f)));
            final String[] pinLabels = new String[] { "Don't Pin", "Pin (No Expiry)", "Pin 1 Hour", "Pin 6 Hours", "Pin 24 Hours", "Pin 7 Days" };
            final long[] pinVals = new long[] { -1L, 0L, 1L, 6L, 24L, 168L };
            pinChipBtn.setOnClickListener(v -> EveAdminDialogUi.showIconActionSheet(
                    this,
                    "Pin to Top of Announcements",
                    pinLabels,
                    new int[] { R.drawable.msg_block, R.drawable.msg_pin, R.drawable.msg_pin, R.drawable.msg_pin, R.drawable.msg_pin, R.drawable.msg_calendar2 },
                    which -> {
                        if (which >= 0 && which < pinVals.length) {
                            pickedPinHours[0] = pinVals[which];
                            pinChipBtn.setText(which == 0 ? "Pin: Off" : pinLabels[which]);
                        }
                    }));
            optsRow.addView(silentToggleBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
            optsRow.addView(pinChipBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
            host.formColumn.addView(optsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
            TextView sendBtn = EveAdminDialogUi.makeSheetButton(activity, "Send Announcement", true, rp);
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
                    final String finalTargetCat = pickedTargetCat[0];
                    final String finalTargetExam = pickedTargetExamId[0];
                    final boolean finalSilent = pickedSilent[0];
                    final boolean finalPin = pickedPinHours[0] >= 0L && scheduledAtMs <= 0L;
                    final long finalPinnedUntil = (finalPin && pickedPinHours[0] > 0L)
                            ? (System.currentTimeMillis() + pickedPinHours[0] * 3_600_000L)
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
                                    .createSimpleBulletin(R.raw.contact_check, scheduledAtMs > 0L ? "Announcement scheduled" : "Announcement delivered").show();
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
                        repo.sendBroadcast(token, title, msg, docId, accessHash, dcId, stEmoji,
                                "", "", "", scheduledAtMs, false, null, null,
                                finalTargetCat, finalTargetExam, finalSilent, finalPin, finalPinnedUntil);
                        repo.postSuccess(cb, null);
                    });
                } catch (Throwable t) {
                    FileLog.e("EveAdminBroadcastsFragment: sendBroadcast click failed", t);
                    BulletinFactory.of(EveAdminBroadcastsFragment.this)
                            .createErrorBulletin("Unable to send announcement.").show();
                }
            });

            host.sheet.setOnShowListener(d -> host.root.resumeEmojiFields());
            showDialog(host.sheet, d -> {
                host.root.pauseEmojiFields();
                host.root.destroyEmojiFields();
            });
        } catch (Throwable t) {
            FileLog.e("EveAdminBroadcastsFragment: showBroadcastComposer failed", t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open announcement composer.").show();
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

    private interface ExamPickCallback {
        void onPicked(String examId, String examName);
    }

    private void pickTargetExamForComposer(ExamPickCallback callback) {
        EveAdminRepository.ExamsCatalogData cachedCatalog = repo.getCachedExamsCatalog();
        if (cachedCatalog != null && !cachedCatalog.exams.isEmpty()) {
            showComposerExamDialog(cachedCatalog.exams, callback);
            return;
        }
        EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData> cb =
                new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
                    @Override
                    public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                        if (destroyed) return;
                        showComposerExamDialog(data != null ? data.exams : Collections.emptyList(), callback);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                .createErrorBulletin(message != null ? message : "Unable to load exams.").show();
                    }
                };
        repo.loadExamsCatalogAsync(cb);
    }

    private void showComposerExamDialog(List<EveAdminModels.AdminExamItem> exams, ExamPickCallback callback) {
        if (exams.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("No exams found.").show();
            return;
        }
        String[] labels = new String[exams.size()];
        for (int i = 0; i < exams.size(); i++) {
            EveAdminModels.AdminExamItem ex = exams.get(i);
            labels[i] = ex.examName + (ex.category.isEmpty() ? "" : (" (" + ex.category + ")"));
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Target Specific Exam",
                labels,
                EveAdminDialogUi.uniformIcons(labels.length, R.drawable.msg_folders),
                idx -> {
                    if (idx >= 0 && idx < exams.size()) {
                        EveAdminModels.AdminExamItem chosen = exams.get(idx);
                        callback.onPicked(chosen.id, chosen.examName);
                    }
                });
    }

    private void showPinExpirySheet(EveAdminModels.BroadcastItem b, boolean currentlyPinned) {
        List<String> labels = new ArrayList<>();
        List<Integer> icons = new ArrayList<>();
        List<Long> hours = new ArrayList<>();
        if (currentlyPinned) {
            labels.add("Unpin Announcement");
            icons.add(R.drawable.msg_block);
            hours.add(-1L);
        }
        labels.add("Pin (No Expiry)");
        icons.add(R.drawable.msg_pin);
        hours.add(0L);
        labels.add("Pin for 1 Hour");
        icons.add(R.drawable.msg_recent);
        hours.add(1L);
        labels.add("Pin for 6 Hours");
        icons.add(R.drawable.msg_recent);
        hours.add(6L);
        labels.add("Pin for 24 Hours");
        icons.add(R.drawable.msg_calendar2);
        hours.add(24L);
        labels.add("Pin for 7 Days");
        icons.add(R.drawable.msg_calendar2);
        hours.add(168L);
        int[] iconArr = new int[icons.size()];
        for (int i = 0; i < icons.size(); i++) iconArr[i] = icons.get(i);
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Pin to Top",
                labels.toArray(new String[0]),
                iconArr,
                which -> {
                    if (which < 0 || which >= hours.size()) return;
                    long h = hours.get(which);
                    boolean nextPin = h >= 0L;
                    long nextUntil = (nextPin && h > 0L) ? (System.currentTimeMillis() + h * 3_600_000L) : 0L;
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, nextPin ? "Announcement pinned" : "Announcement unpinned").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Pin update failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.pinBroadcast(token, b.id, nextPin, nextUntil);
                        repo.postSuccess(cb, null);
                    });
                });
    }

    private void showQuizResultsDialog(EvePollModel poll) {
        StringBuilder sb = new StringBuilder();
        sb.append(EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.question)).append("\n\n");
        for (int i = 0; i < poll.options.size(); i++) {
            int votes = poll.getOptionVotes(i);
            int pct = poll.totalVotes > 0 ? Math.round((votes * 100f) / poll.totalVotes) : 0;
            String opt = EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.options.get(i));
            boolean isCorrect = poll.isQuiz && poll.correctOptionIndex == i;
            sb.append(isCorrect ? "[Correct] " : "")
                    .append(opt)
                    .append(" — ")
                    .append(votes)
                    .append(" (")
                    .append(pct)
                    .append("%)\n");
        }
        if (poll.isQuiz && poll.accuracyPercent >= 0) {
            sb.append("\nOverall Accuracy: ").append(poll.accuracyPercent).append("%\n");
        }
        if (poll.isQuiz && !TextUtils.isEmpty(poll.explanation)) {
            sb.append("\nExplanation:\n").append(EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.explanation));
        }
        EveAdminDialogUi.showTextDialog(
                this,
                poll.isQuiz ? "Quiz Results (" + poll.totalVotes + " votes)" : "Poll Results (" + poll.totalVotes + " votes)",
                sb.toString().trim());
    }

    private void toggleQuizStatus(EvePollModel poll) {
        boolean targetActive = !poll.active;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void unused) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, targetActive ? "Quiz reopened" : "Quiz closed").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBroadcastsFragment.this)
                        .createErrorBulletin(message != null ? message : "Status update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.setPollActive(token, poll.id, targetActive);
            repo.postSuccess(cb, null);
        });
    }

    private void confirmDeleteQuiz(EvePollModel poll) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Delete Quiz")
                .setMessage("Remove \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.question) + "\" from Announcements?")
                .setPositiveButton("Delete", (d, w) -> {
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Quiz deleted").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminBroadcastsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Delete failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.deletePoll(token, poll.id);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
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
        builder.setTitle("Delete Announcement");
        builder.setMessage("Remove " + targetLabel + " from announcements history?");
        builder.setPositiveButton("Delete", (d, w) -> {
            final List<EveAdminModels.BroadcastItem> prev = new ArrayList<>(broadcasts);
            List<EveAdminModels.BroadcastItem> remaining = new ArrayList<>(broadcasts.size());
            for (EveAdminModels.BroadcastItem item : broadcasts) {
                if (!b.id.equals(item.id)) remaining.add(item);
            }
            EveAdminUiChrome.runWithUndo(
                    this,
                    "Announcement deleted",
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
