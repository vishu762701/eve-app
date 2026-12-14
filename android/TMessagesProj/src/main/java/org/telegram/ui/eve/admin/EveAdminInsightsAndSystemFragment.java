package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.view.View;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EveLeaderboardFragment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-native Java Results, Analytics, App Configuration & System Health hub.
 */
public class EveAdminInsightsAndSystemFragment extends BaseFragment {

    private static final int ID_EXAM_ANALYTICS = 101;
    private static final int ID_LEADERBOARD = 102;
    private static final int ID_FUNNEL_SUMMARY = 110;
    private static final int ID_FUNNEL_RETENTION = 111;
    private static final int ID_FUNNEL_PER_EXAM = 112;
    private static final int ID_GAPS_SUMMARY = 120;
    private static final int ID_GAPS_REVIEW = 121;
    private static final int BASE_GAP_EXAM_ID = 400;
    private static final int ID_REV_GROSS = 130;
    private static final int ID_REV_SUBS = 131;
    private static final int ID_EXPORT_EXAMS = 105;
    private static final int ID_EXPORT_CSV_STUDENTS = 106;
    private static final int ID_EXPORT_CSV_ATTEMPTS = 107;
    private static final int ID_EXPORT_CSV_QUESTIONS = 108;

    private static final int ID_SERVICE_HEALTH = 301;
    private static final int ID_AI_HEALTH = 302;
    private static final int ID_FAILED_JOBS = 303;
    private static final int ID_INCIDENTS_BOARD = 304;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminProfile profile;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean destroyed = false;
    private boolean loading = true;
    private boolean forbidden = false;
    private String errorText = "";
    private List<EveAdminModels.SystemServiceStatus> serviceStatuses = new ArrayList<>();
    private List<EveAdminModels.GenerationJobItem> generationJobs = new ArrayList<>();
    private EveAdminModels.AppConfigModel appConfig;
    private EveAdminModels.FunnelAnalyticsData funnel;
    private EveAdminModels.ContentGapsData contentGaps;
    private EveAdminModels.RevenueAnalyticsData revenue;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::loadLiveHealth);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadLiveHealth);

    public EveAdminInsightsAndSystemFragment(EveAdminModels.AdminProfile profile) {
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
                "Analytics & Health",
                null,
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

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void loadLiveHealth() {
        if (destroyed) return;
        boolean initialEmpty = serviceStatuses.isEmpty() && generationJobs.isEmpty() && appConfig == null;
        if (initialEmpty) {
            loading = true;
            errorText = "";
            if (chrome != null) chrome.hideEmptyState();
            updateList();
        }
        repo.loadInsightsOverviewAsync(profile, new EveAdminRepository.ResultCallback<EveAdminRepository.InsightsBundle>() {
            @Override
            public void onSuccess(EveAdminRepository.InsightsBundle data) {
                if (destroyed) return;
                loading = false;
                errorText = "";
                autoSync.markSynced();
                if (data != null) {
                    appConfig = data.appConfig;
                    serviceStatuses = data.serviceStatuses;
                    generationJobs = data.generationJobs;
                    funnel = data.funnel;
                    contentGaps = data.contentGaps;
                    revenue = data.revenue;
                }
                if (chrome != null) chrome.hideEmptyState();
                updateList();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loading = false;
                forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                autoSync.markSynced();
                String err = message != null && !message.trim().isEmpty() ? message : "Unable to load insights.";
                errorText = err;
                EveErrorReporter.reportAsyncFailure("EveAdminInsightsAndSystemFragment", "loadLiveHealth", err, httpStatus);
                if (serviceStatuses.isEmpty() && generationJobs.isEmpty() && appConfig == null && chrome != null) {
                    chrome.showErrorState(
                            forbidden ? "Permission Required" : "Could not load analytics & health",
                            forbidden ? "Your admin role does not include analytics or system health permissions." : err,
                            EveAdminInsightsAndSystemFragment.this::loadLiveHealth);
                } else {
                    BulletinFactory.of(EveAdminInsightsAndSystemFragment.this).createErrorBulletin(err).show();
                }
            }
        });
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (loading && serviceStatuses.isEmpty() && generationJobs.isEmpty() && appConfig == null) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("Analytics & Exports"));
        if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXAM_ANALYTICS,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_stats,
                    "Exam & Score Analytics",
                    "Attempts, average and highest scores per exam",
                    null));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LEADERBOARD,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_groups,
                "Student Leaderboard",
                "Overall student rankings across EVE exams",
                null));
        if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_EXPORT_DATA)) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXPORT_CSV_STUDENTS,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_download,
                    "Export Students CSV",
                    "Share CSV sheet of registered students",
                    "CSV"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXPORT_CSV_ATTEMPTS,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_download,
                    "Export Attempts CSV",
                    "Share CSV sheet of test scores & attempts",
                    "CSV"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXPORT_CSV_QUESTIONS,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_download,
                    "Export Questions CSV",
                    "Share CSV sheet of exam question bank",
                    "CSV"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXPORT_EXAMS,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_download,
                    "Export All Exam Data",
                    "Copy full exam export JSON to clipboard",
                    null));
        }
        items.add(UItem.asShadow(null));

        if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) {
            if (funnel != null) {
                items.add(UItem.asHeader("Student Funnel & Retention"));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_FUNNEL_SUMMARY,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_stats,
                        "Activation & Test Completion",
                        String.format(Locale.US, "%d / %d completed • %.1f%% completion • %d abandoned",
                                funnel.studentsCompleted, funnel.totalStudents,
                                funnel.sessionCompletionRatePct, funnel.abandonedSessions),
                        String.format(Locale.US, "%.1f%%", funnel.activationRatePct)));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_FUNNEL_RETENTION,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_groups,
                        "Retention & Repeat Practice",
                        String.format(Locale.US, "7d: %.1f%% (%d) • 30d: %.1f%% (%d) • %d repeat",
                                funnel.retention7dPct, funnel.activeStudents7d,
                                funnel.retention30dPct, funnel.activeStudents30d, funnel.repeatStudents),
                        String.format(Locale.US, "%.1f%% 7d", funnel.retention7dPct)));
                if (!funnel.perExamFunnel.isEmpty()) {
                    EveAdminModels.ExamFunnelItem top = funnel.perExamFunnel.get(0);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            ID_FUNNEL_PER_EXAM,
                            IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                            R.drawable.msg_list,
                            "Per-Exam Completion Rates",
                            String.format(Locale.US, "Top: %s (%.1f%% • %d/%d)",
                                    EveAnimatedEmojiHelper.stripMarkupToPlainText(top.examName),
                                    top.completionRatePct, top.completedAttempts, top.sessionsStarted),
                            funnel.perExamFunnel.size() + " exams"));
                }
                items.add(UItem.asShadow(null));
            }

            if (contentGaps != null) {
                items.add(UItem.asHeader("Catalog Content Gaps"));
                int totalIssues = contentGaps.missingSyllabusCount + contentGaps.zeroQuestionBankCount + contentGaps.failedGenerationCount;
                IconBackgroundColors gapBg = totalIssues > 0 ? IconBackgroundColors.ORANGE : IconBackgroundColors.GREEN;
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_GAPS_SUMMARY,
                        gapBg.top, gapBg.bottom,
                        R.drawable.msg_folders,
                        "Exam Catalog Readiness",
                        String.format(Locale.US, "%d no syllabus • %d zero questions • %d failed AI • %d zero attempts",
                                contentGaps.missingSyllabusCount, contentGaps.zeroQuestionBankCount,
                                contentGaps.failedGenerationCount, contentGaps.zeroAttemptsCount),
                        totalIssues > 0 ? (totalIssues + " gaps") : "Clean"));
                List<GapActionEntry> actionableGaps = collectActionableGapEntries(contentGaps);
                for (int i = 0; i < actionableGaps.size(); i++) {
                    GapActionEntry g = actionableGaps.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_GAP_EXAM_ID + i,
                            g.urgent ? IconBackgroundColors.RED.top : IconBackgroundColors.ORANGE_DEEP.top,
                            g.urgent ? IconBackgroundColors.RED.bottom : IconBackgroundColors.ORANGE_DEEP.bottom,
                            R.drawable.msg_edit,
                            EveAnimatedEmojiHelper.stripMarkupToPlainText(g.item.examName),
                            g.reason + " • " + g.item.category + " • Tap to fix",
                            g.badge));
                }
                if (contentGaps.pendingReviewTestsCount > 0) {
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            ID_GAPS_REVIEW,
                            IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                            R.drawable.msg_view_file,
                            "Tests Waiting Review",
                            "Pending/paused AI tests in Review Queue",
                            String.valueOf(contentGaps.pendingReviewTestsCount)));
                }
                items.add(UItem.asShadow(null));
            }
        }

        if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM) && revenue != null) {
            items.add(UItem.asHeader("Premium Revenue Analytics"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REV_GROSS,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_payment_card,
                    String.format(Locale.US, "Gross: \u20B9%d • 14d: \u20B9%d", revenue.grossRevenueInr, revenue.last14dRevenueInr),
                    String.format(Locale.US, "%d paid • %d pending • %d failed • %d refunded",
                            revenue.paidOrdersCount, revenue.pendingOrdersCount,
                            revenue.failedOrdersCount, revenue.refundedOrdersCount),
                    "14d view"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REV_SUBS,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.settings_premium,
                    "Active Premium Subscribers",
                    String.format(Locale.US, "%d lifetime • %d expiring in 7d • %.1f%% success",
                            revenue.lifetimeSubscribers, revenue.expiringSoon7d, revenue.orderSuccessRatePct),
                    String.valueOf(revenue.activeSubscribers)));
            items.add(UItem.asShadow("Tap Gross Revenue row above for the 14-day daily revenue breakdown."));
        }

        boolean canViewAnalytics = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
        boolean canRunAiHealth = EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_CONFIG,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean canViewJobs = EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                EveAdminModels.RIGHT_MANAGE_EXAMS);

        if (canViewAnalytics || canRunAiHealth || canViewJobs) {
            items.add(UItem.asHeader("System Health"));
            if (canViewAnalytics) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_INCIDENTS_BOARD,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_warning,
                        "Health & Incidents Board",
                        "Crashes, API usage, cron & AI generation errors",
                        "Open"));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_SERVICE_HEALTH,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_select,
                        "Service & Infrastructure Health",
                        EveAdminSystemHealthFragment.buildSummarySubtitle(serviceStatuses),
                        serviceStatuses.isEmpty() ? null : String.valueOf(serviceStatuses.size())));
            }
            if (canRunAiHealth) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_AI_HEALTH,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_stats,
                        "AI Provider Health Probe",
                        "Check live AI generation connectivity",
                        null));
            }
            if (canViewJobs) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_FAILED_JOBS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_list,
                        "Generation Jobs & Retry",
                        "Inspect failed or queued AI generation jobs",
                        generationJobs.size() + " jobs"));
            }
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        switch (item.id) {
            case ID_EXAM_ANALYTICS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamAnalyticsFragment());
                break;
            case ID_LEADERBOARD:
                EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment("", "Overall Leaderboard", true));
                break;
            case ID_EXPORT_CSV_STUDENTS:
                exportCsvDataset("students");
                break;
            case ID_EXPORT_CSV_ATTEMPTS:
                exportCsvDataset("attempts");
                break;
            case ID_EXPORT_CSV_QUESTIONS:
                exportCsvDataset("questions");
                break;
            case ID_EXPORT_EXAMS:
                exportExams();
                break;
            case ID_FUNNEL_PER_EXAM:
                showPerExamFunnelDialog();
                break;
            case ID_GAPS_SUMMARY:
                showContentGapsBreakdown();
                break;
            case ID_GAPS_REVIEW:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
                break;
            case ID_REV_GROSS:
                showRevenue14dDialog();
                break;
            case ID_INCIDENTS_BOARD:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminIncidentsBoardFragment(profile));
                break;
            case ID_SERVICE_HEALTH:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminSystemHealthFragment(serviceStatuses));
                break;
            case ID_AI_HEALTH:
                if (EveAdminUiChrome.hasAnyRight(profile,
                        EveAdminModels.RIGHT_MANAGE_CONFIG,
                        EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                        EveAdminModels.RIGHT_MANAGE_QUESTIONS)) {
                    runAiProbe();
                }
                break;
            case ID_FAILED_JOBS:
                if (EveAdminUiChrome.hasAnyRight(profile,
                        EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                        EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                        EveAdminModels.RIGHT_MANAGE_EXAMS)) {
                    EveAdminDialogUi.showGenerationJobsSheet(this, repo, generationJobs, this::loadLiveHealth);
                }
                break;
            default:
                if (item.id >= BASE_GAP_EXAM_ID && contentGaps != null) {
                    int gIdx = item.id - BASE_GAP_EXAM_ID;
                    List<GapActionEntry> entries = collectActionableGapEntries(contentGaps);
                    if (gIdx >= 0 && gIdx < entries.size()) {
                        openGapExamTarget(entries.get(gIdx), view);
                    }
                }
                break;
        }
    }

    private void exportCsvDataset(String type) {
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Preparing " + type + " CSV...").show();
        EveAdminRepository.ResultCallback<EveAdminModels.CsvExportBundle> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.CsvExportBundle>() {
                    @Override
                    public void onSuccess(EveAdminModels.CsvExportBundle bundle) {
                        if (destroyed || bundle == null) return;
                        EveAdminUiChrome.shareCsvFile(
                                EveAdminInsightsAndSystemFragment.this,
                                bundle.filename,
                                bundle.csv,
                                "Share " + type + " CSV (" + bundle.rowCount + " rows)");
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        errCb().onError(message, httpStatus);
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.exportCsv(token, type)));
    }

    private void exportExams() {
        repo.runWithAdminToken(errCb(), token -> {
            JSONObject data = repo.exportExams(token);
            repo.postSuccess(new EveAdminRepository.ResultCallback<JSONObject>() {
                @Override
                public void onSuccess(JSONObject obj) {
                    String preview = obj != null ? obj.toString() : "{}";
                    if (preview.length() > 1500) {
                        preview = preview.substring(0, 1500) + "\n... (truncated preview)";
                    }
                    AndroidUtilities.addToClipboard(obj != null ? obj.toString() : "{}");
                    showAlert("Exported Exam JSON (Copied)", preview);
                }
                @Override public void onError(String message, int httpStatus) {
                    errCb().onError(message, httpStatus);
                }
            }, data);
        });
    }

    private void runAiProbe() {
        repo.runWithAdminToken(errCb(), token -> {
            JSONObject res = repo.checkAiHealth(token);
            repo.postSuccess(new EveAdminRepository.ResultCallback<JSONObject>() {
                @Override
                public void onSuccess(JSONObject obj) {
                    showAlert("AI Health Probe", obj != null ? obj.toString() : "OK");
                }
                @Override public void onError(String message, int httpStatus) {
                    errCb().onError(message, httpStatus);
                }
            }, res);
        });
    }

    private static final class GapActionEntry {
        final EveAdminModels.GapExamItem item;
        final String reason;
        final String badge;
        final boolean urgent;
        final boolean preferQuestions;

        GapActionEntry(EveAdminModels.GapExamItem item, String reason, String badge, boolean urgent, boolean preferQuestions) {
            this.item = item;
            this.reason = reason;
            this.badge = badge;
            this.urgent = urgent;
            this.preferQuestions = preferQuestions;
        }
    }

    private List<GapActionEntry> collectActionableGapEntries(EveAdminModels.ContentGapsData gaps) {
        List<GapActionEntry> out = new ArrayList<>();
        if (gaps == null) return out;
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (EveAdminModels.GapExamItem g : gaps.failedGeneration) {
            if (out.size() >= 6) break;
            if (g != null && !g.id.isEmpty() && seen.add(g.id)) {
                out.add(new GapActionEntry(g, "Failed AI generation", "AI Fail", true, false));
            }
        }
        for (EveAdminModels.GapExamItem g : gaps.zeroQuestionBank) {
            if (out.size() >= 6) break;
            if (g != null && !g.id.isEmpty() && seen.add(g.id)) {
                out.add(new GapActionEntry(g, "Zero questions or tests", "0 Qs", true, true));
            }
        }
        for (EveAdminModels.GapExamItem g : gaps.missingSyllabus) {
            if (out.size() >= 6) break;
            if (g != null && !g.id.isEmpty() && seen.add(g.id)) {
                out.add(new GapActionEntry(g, "Missing syllabus", "No PDF", false, false));
            }
        }
        return out;
    }

    private void openGapExamTarget(GapActionEntry entry, View anchor) {
        if (destroyed || entry == null || entry.item == null) return;
        EveAdminModels.DashboardSnapshot snap = repo.getCachedSnapshot();
        EveAdminModels.AdminExamItem found = null;
        List<EveAdminModels.AdminGeneratedTestItem> tests = snap != null ? snap.generatedTests : null;
        if (snap != null && snap.exams != null) {
            for (EveAdminModels.AdminExamItem ex : snap.exams) {
                if (ex != null && entry.item.id.equals(ex.id)) {
                    found = ex;
                    break;
                }
            }
        }
        if (found != null) {
            presentGapExamOptions(found, tests, entry.preferQuestions, anchor);
            return;
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed || data == null || data.exams == null) return;
                for (EveAdminModels.AdminExamItem ex : data.exams) {
                    if (ex != null && entry.item.id.equals(ex.id)) {
                        presentGapExamOptions(ex, data.generatedTests, entry.preferQuestions, anchor);
                        return;
                    }
                }
                BulletinFactory.of(EveAdminInsightsAndSystemFragment.this).createErrorBulletin("Exam not found.").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) errCb().onError(message, httpStatus);
            }
        });
    }

    private void presentGapExamOptions(
            EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> tests,
            boolean preferQuestions,
            @Nullable View anchor) {
        if (anchor != null) {
            ItemOptions opts = ItemOptions.makeOptions(this, anchor);
            opts.add(R.drawable.msg_folders, "Open Exam Detail & Syllabus", () ->
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(exam, tests, this::loadLiveHealth)));
            opts.add(R.drawable.msg_edit, "Open Question Bank", () ->
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionsFragment(exam)));
            opts.show();
        } else if (preferQuestions) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionsFragment(exam));
        } else {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(exam, tests, this::loadLiveHealth));
        }
    }

    private void showPerExamFunnelDialog() {
        if (funnel == null || funnel.perExamFunnel.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (EveAdminModels.ExamFunnelItem e : funnel.perExamFunnel) {
            sb.append(EveAnimatedEmojiHelper.stripMarkupToPlainText(e.examName))
                    .append(": ")
                    .append(String.format(Locale.US, "%.1f%%", e.completionRatePct))
                    .append(" (")
                    .append(e.completedAttempts)
                    .append("/")
                    .append(e.sessionsStarted)
                    .append(")\n");
        }
        showAlert("Per-Exam Completion Rates", sb.toString().trim());
    }

    private void showRevenue14dDialog() {
        if (revenue == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "Gross: \u20B9%d | 30d: \u20B9%d | 14d: \u20B9%d | 7d: \u20B9%d\n",
                revenue.grossRevenueInr, revenue.last30dRevenueInr, revenue.last14dRevenueInr, revenue.last7dRevenueInr));
        sb.append(String.format(Locale.US, "Orders: %d paid, %d pending, %d failed, %d refunded\n\n",
                revenue.paidOrdersCount, revenue.pendingOrdersCount, revenue.failedOrdersCount, revenue.refundedOrdersCount));
        sb.append("Last 14 Days:\n");
        if (revenue.daily14dBreakdown.isEmpty()) {
            sb.append("No daily entries.");
        } else {
            for (EveAdminModels.DailyRevenuePoint p : revenue.daily14dBreakdown) {
                sb.append(p.date).append("  \u2022  \u20B9").append(p.revenueInr)
                        .append(" (").append(p.paidCount).append(" paid)\n");
            }
        }
        showAlert("14-Day Revenue & Orders", sb.toString().trim());
    }

    private void showContentGapsBreakdown() {
        if (contentGaps == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("Active exams: ").append(contentGaps.totalActiveExams).append("\n");
        appendGapGroup(sb, "Missing Syllabus", contentGaps.missingSyllabus);
        appendGapGroup(sb, "Zero Questions / Tests", contentGaps.zeroQuestionBank);
        appendGapGroup(sb, "Failed AI Generation", contentGaps.failedGeneration);
        appendGapGroup(sb, "Zero Student Attempts", contentGaps.zeroAttempts);
        showAlert("Catalog Content Gaps", sb.toString().trim());
    }

    private static void appendGapGroup(StringBuilder sb, String label, List<EveAdminModels.GapExamItem> list) {
        sb.append("\n").append(label).append(" (").append(list.size()).append("):");
        if (list.isEmpty()) {
            sb.append(" None");
            return;
        }
        int limit = Math.min(8, list.size());
        for (int i = 0; i < limit; i++) {
            EveAdminModels.GapExamItem item = list.get(i);
            sb.append("\n• ").append(EveAnimatedEmojiHelper.stripMarkupToPlainText(item.examName));
        }
        if (list.size() > limit) {
            sb.append("\n• ... and ").append(list.size() - limit).append(" more");
        }
    }

    private void showAlert(String title, String message) {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private <T> EveAdminRepository.ResultCallback<T> errCb() {
        return new EveAdminRepository.ResultCallback<T>() {
            @Override public void onSuccess(T data) {}
            @Override public void onError(String message, int httpStatus) {
                String err = message != null && !message.trim().isEmpty() ? message : "Action failed.";
                EveErrorReporter.reportAsyncFailure("EveAdminInsightsAndSystemFragment", "actionRequest", err, httpStatus);
                BulletinFactory.of(EveAdminInsightsAndSystemFragment.this).createErrorBulletin(err).show();
            }
        };
    }
}
