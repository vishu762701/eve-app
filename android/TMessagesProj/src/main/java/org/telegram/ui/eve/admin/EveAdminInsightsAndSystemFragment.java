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
    private static final int ID_GAPS_SUMMARY = 120;
    private static final int ID_GAPS_REVIEW = 121;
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
    private String errorText = "";
    private List<EveAdminModels.SystemServiceStatus> serviceStatuses = new ArrayList<>();
    private List<EveAdminModels.GenerationJobItem> generationJobs = new ArrayList<>();
    private EveAdminModels.AppConfigModel appConfig;
    private EveAdminModels.FunnelAnalyticsData funnel;
    private EveAdminModels.ContentGapsData contentGaps;
    private EveAdminModels.RevenueAnalyticsData revenue;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::loadLiveHealth);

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
        loadLiveHealth();
        return chrome.rootView;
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
        autoSync.destroy();
        super.onFragmentDestroy();
    }

    private void loadLiveHealth() {
        if (destroyed) return;
        boolean initialEmpty = serviceStatuses.isEmpty() && generationJobs.isEmpty() && appConfig == null;
        if (initialEmpty) {
            loading = true;
            errorText = "";
            if (chrome != null) chrome.hideEmptyState();
            if (listView != null && listView.adapter != null) listView.adapter.update(true);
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
                if (listView != null && listView.adapter != null) {
                    listView.adapter.update(true);
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loading = false;
                autoSync.markSynced();
                String err = message != null && !message.trim().isEmpty() ? message : "Unable to load insights.";
                errorText = err;
                EveErrorReporter.reportAsyncFailure("EveAdminInsightsAndSystemFragment", "loadLiveHealth", err, httpStatus);
                if (serviceStatuses.isEmpty() && generationJobs.isEmpty() && appConfig == null && chrome != null) {
                    chrome.showErrorState("Could not load analytics & health", err, EveAdminInsightsAndSystemFragment.this::loadLiveHealth);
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
                    R.drawable.msg_payment,
                    String.format(Locale.US, "Gross Revenue: \u20B9%d", revenue.grossRevenueInr),
                    String.format(Locale.US, "30d: \u20B9%d • 7d: \u20B9%d • %.1f%% order success",
                            revenue.last30dRevenueInr, revenue.last7dRevenueInr, revenue.orderSuccessRatePct),
                    revenue.paidOrdersCount + " paid"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REV_SUBS,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.settings_premium,
                    "Active Premium Subscribers",
                    String.format(Locale.US, "%d lifetime • %d expiring in 7d • %d failed orders",
                            revenue.lifetimeSubscribers, revenue.expiringSoon7d, revenue.failedOrdersCount),
                    String.valueOf(revenue.activeSubscribers)));
            items.add(UItem.asShadow(null));
        }

        if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) {
            items.add(UItem.asHeader("System Health"));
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
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_AI_HEALTH,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_stats,
                    "AI Provider Health Probe",
                    "Check live AI generation connectivity",
                    null));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_FAILED_JOBS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_list,
                    "Generation Jobs & Retry",
                    "Inspect failed or queued AI generation jobs",
                    generationJobs.size() + " jobs"));
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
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
            case ID_GAPS_SUMMARY:
                showContentGapsBreakdown();
                break;
            case ID_GAPS_REVIEW:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
                break;
            case ID_INCIDENTS_BOARD:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminIncidentsBoardFragment(profile));
                break;
            case ID_SERVICE_HEALTH:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminSystemHealthFragment(serviceStatuses));
                break;
            case ID_AI_HEALTH:
                runAiProbe();
                break;
            case ID_FAILED_JOBS:
                EveAdminDialogs.showGenerationJobsDialog(this, repo, generationJobs, this::loadLiveHealth);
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
