package org.telegram.ui.eve.admin;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Health & Incidents Board consolidating open crashes, monthly AI API usage,
 * cron scheduler state, and exam AI generation errors, each with "Open details".
 */
public class EveAdminIncidentsBoardFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int ID_RETRY = 101;
    private static final int ID_OPEN_CRASHES = 201;
    private static final int ID_OPEN_API_USAGE = 202;
    private static final int ID_OPEN_CRON_DETAILS = 203;
    private static final int ID_OPEN_GEN_QUEUE = 204;
    private static final int BASE_CRASH_ID = 1000;
    private static final int BASE_GEN_ERR_ID = 2000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable
    private final EveAdminModels.AdminProfile profile;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;

    private EveAdminModels.IncidentsBoardData board;
    private String searchQuery = "";
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminIncidentsBoardFragment(@Nullable EveAdminModels.AdminProfile profile) {
        this.profile = profile;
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

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Health & Incidents",
                "Loading...",
                true,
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

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Filter incidents", getResourceProvider(), q -> {
                searchQuery = q;
                updateList();
            });
        }

        fragmentView = chrome.rootView;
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
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload() {
        if (destroyed) return;
        loading = board == null;
        errorText = "";
        if (loading) updateList();

        EveAdminRepository.ResultCallback<EveAdminModels.IncidentsBoardData> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.IncidentsBoardData>() {
                    @Override
                    public void onSuccess(EveAdminModels.IncidentsBoardData data) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        board = data;
                        if (simpleActionBar != null && board != null) {
                            simpleActionBar.setSubtitle(board.openCrashesCount + " open crashes • "
                                    + board.generationErrors.size() + " gen errors");
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load incidents board.";
                        EveErrorReporter.reportAsyncFailure("EveAdminIncidentsBoardFragment", "reload", errorText, httpStatus);
                        if (board != null) {
                            BulletinFactory.of(EveAdminIncidentsBoardFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchIncidentsBoard(token)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && board == null && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Incidents Board", errorText, this::reload);
            } else if (!loading && errorText.isEmpty() && board == null) {
                chrome.showEmptyState(
                        "No Incident Telemetry",
                        "No crash or scheduler telemetry available yet.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        "Refresh",
                        this::reload);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Incidents Sync",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && board == null) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }
        if (board == null) {
            items.add(UItem.asShadow("No incident telemetry available yet."));
            return;
        }

        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";

        // 1. Crashes Summary + Top Open Crashes
        items.add(UItem.asHeader("Crash Telemetry"));
        IconBackgroundColors crashBg = board.openCrashesCount > 0 ? IconBackgroundColors.RED : IconBackgroundColors.GREEN;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_OPEN_CRASHES,
                crashBg.top, crashBg.bottom,
                R.drawable.settings_sounds,
                "App Crashes & Security Events",
                board.openCrashesCount + " unresolved crash signatures",
                "Open details"));
        for (int i = 0; i < board.topCrashes.size(); i++) {
            EveAdminModels.CrashSignatureItem c = board.topCrashes.get(i);
            if (!q.isEmpty() && !c.plainEnglishSummary.toLowerCase(Locale.US).contains(q)
                    && !c.whereItHappened.toLowerCase(Locale.US).contains(q)) {
                continue;
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_CRASH_ID + i,
                    IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                    R.drawable.msg_warning,
                    c.plainEnglishSummary,
                    c.whereItHappened + " • " + c.occurrenceCount + "x",
                    "Open details"));
        }
        items.add(UItem.asShadow(null));

        // 2. API Usage
        items.add(UItem.asHeader("AI API Usage"));
        String usageMonth = !TextUtils.isEmpty(board.apiYearMonth) ? board.apiYearMonth : "This month";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_OPEN_API_USAGE,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_recent,
                "Monthly Gemini API Usage (" + usageMonth + ")",
                board.apiCalls + " calls • " + board.apiSuccessCalls + " ok • " + board.apiFailedCalls + " failed",
                "Open details"));
        items.add(UItem.asShadow(null));

        // 3. Cron & Scheduler Health
        items.add(UItem.asHeader("Cron & Scheduled Tasks"));
        String cronSub = "Last run: " + (board.cronLastRunAt > 0 ? EveAdminUiChrome.formatDateTime(board.cronLastRunAt) : "Not recorded")
                + " • " + board.autoGenExamsCount + " auto-gen exams"
                + " • " + board.pendingScheduledBroadcasts + " scheduled broadcasts"
                + (board.staleLeasesCount > 0 ? (" • " + board.staleLeasesCount + " stale locks") : "");
        IconBackgroundColors cronBg = board.staleLeasesCount > 0 || "failed".equalsIgnoreCase(board.cronLastStatus)
                ? IconBackgroundColors.ORANGE : IconBackgroundColors.BLUE;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_OPEN_CRON_DETAILS,
                cronBg.top, cronBg.bottom,
                R.drawable.msg_stats,
                "Worker Cron Status (" + board.cronLastStatus + ")",
                cronSub,
                "Open details"));
        items.add(UItem.asShadow(null));

        // 4. Generation Errors
        items.add(UItem.asHeader("AI Generation Errors (" + board.generationErrors.size() + ")"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_OPEN_GEN_QUEUE,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_list,
                "Generated-Test Review & Errors",
                board.generationErrors.size() + " exam errors • " + board.failedJobs.size() + " failed jobs",
                "Open details"));
        for (int i = 0; i < board.generationErrors.size(); i++) {
            EveAdminModels.GenerationErrorItem err = board.generationErrors.get(i);
            if (!q.isEmpty() && !err.examName.toLowerCase(Locale.US).contains(q)
                    && !err.error.toLowerCase(Locale.US).contains(q)) {
                continue;
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_GEN_ERR_ID + i,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_warning,
                    EveAnimatedEmojiHelper.decode(err.examName, null),
                    err.error + (err.timestamp > 0 ? (" • " + EveAdminUiChrome.formatDateTime(err.timestamp)) : ""),
                    "Open details"));
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_OPEN_CRASHES || (item.id >= BASE_CRASH_ID && item.id < BASE_GEN_ERR_ID)) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminCrashReportsFragment(profile));
        } else if (item.id == ID_OPEN_API_USAGE) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminApiUsageFragment());
        } else if (item.id == ID_OPEN_CRON_DETAILS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminInsightsAndSystemFragment(profile));
        } else if (item.id == ID_OPEN_GEN_QUEUE || item.id >= BASE_GEN_ERR_ID) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
        }
    }
}
