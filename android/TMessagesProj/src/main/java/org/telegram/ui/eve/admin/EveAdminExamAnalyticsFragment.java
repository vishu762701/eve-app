package org.telegram.ui.eve.admin;


import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen Exam & Score Analytics screen with attempt totals, average and highest score per exam,
 * and direct navigation into {@link EveAdminExamDetailFragment}.
 */
public class EveAdminExamAnalyticsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_TIME_RANGE = 2;
    private static final int SUB_RANGE_7D = 11;
    private static final int SUB_RANGE_30D = 12;
    private static final int SUB_RANGE_ALL = 13;
    private static final int ID_RETRY = 101;
    private static final int ID_BAR_CHART = 160;
    private static final int ID_FILTER_TOPIC_EXAM = 170;
    private static final int ID_SUM_ATTEMPTS = 201;
    private static final int ID_SUM_EXAMS = 202;
    private static final int ID_SUM_AVG = 203;
    private static final int ID_SUM_DIFF_SUMMARY = 204;
    private static final int BASE_EXAM_ID = 1000;
    private static final int BASE_QUESTION_ID = 5000;
    private static final int BASE_WEAK_TOPIC_ID = 8000;
    private static final int BASE_QUALITY_ID = 9000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private SimpleActionBarMenuItem rangeMenuItem;
    @Nullable private ActionBarMenuSubItem range7dItem;
    @Nullable private ActionBarMenuSubItem range30dItem;
    @Nullable private ActionBarMenuSubItem rangeAllItem;
    @Nullable private EveAdminModels.ScopedExamAnalyticsBundle scopedBundle;
    private List<EveAdminModels.ExamAnalyticsItem> analytics = Collections.emptyList();
    private List<EveAdminModels.QuestionAnalyticsItem> questionAnalytics = Collections.emptyList();
    private List<EveAdminModels.WeakTopicItem> weakTopics = Collections.emptyList();
    private List<EveAdminModels.QuestionQualityItem> questionQuality = Collections.emptyList();
    @Nullable private EveAdminModels.AdminExamItem selectedTopicExam;
    private String searchQuery = "";
    private int selectedDays = 0;
    private boolean loading = true;
    private boolean forbidden = false;
    private boolean openingExam = false;
    private boolean destroyed = false;
    private String errorText = "";
    private int reloadSeq = 0;
    @Nullable private Runnable reloadTimeoutRunnable;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminExamAnalyticsFragment() {
        this(null);
    }

    public EveAdminExamAnalyticsFragment(@Nullable EveAdminModels.AdminExamItem initialScopeExam) {
        this.selectedTopicExam = initialScopeExam;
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

        List<EveAdminModels.ExamAnalyticsItem> cachedAnalytics =
                selectedTopicExam == null ? repo.getCachedExamAnalytics() : Collections.emptyList();
        if (cachedAnalytics != null && !cachedAnalytics.isEmpty()) {
            List<EveAdminModels.ExamAnalyticsItem> sortedCached = new ArrayList<>(cachedAnalytics);
            Collections.sort(sortedCached, new Comparator<EveAdminModels.ExamAnalyticsItem>() {
                @Override
                public int compare(EveAdminModels.ExamAnalyticsItem a, EveAdminModels.ExamAnalyticsItem b) {
                    int byAttempts = Integer.compare(b.attemptCount, a.attemptCount);
                    if (byAttempts != 0) return byAttempts;
                    return a.examName.compareToIgnoreCase(b.examName);
                }
            });
            analytics = sortedCached;
            loading = false;
        }

        String headerTitle = selectedTopicExam != null
                ? ("Insights: " + EveAnimatedEmojiHelper.stripMarkupToPlainText(selectedTopicExam.examName))
                : "Exam & Score Analytics";
        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                headerTitle,
                analytics.isEmpty() ? "Loading analytics..." : (rangeLabelForDays(selectedDays) + " \u2022 " + analytics.size() + " exams"),
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == SUB_RANGE_7D) {
                            selectDays(7);
                        } else if (id == SUB_RANGE_30D) {
                            selectDays(30);
                        } else if (id == SUB_RANGE_ALL) {
                            selectDays(0);
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search exam or question", getResourceProvider(), q -> {
                searchQuery = q;
                updateList();
            });
            rangeMenuItem = menu.addItem(MENU_TIME_RANGE, R.drawable.msg_calendar2, getResourceProvider());
            rangeMenuItem.setContentDescription("Time Range Filter");
            range7dItem = rangeMenuItem.addSubItem(SUB_RANGE_7D, R.drawable.msg_calendar2, "7 Days");
            range30dItem = rangeMenuItem.addSubItem(SUB_RANGE_30D, R.drawable.msg_calendar2, "30 Days");
            rangeAllItem = rangeMenuItem.addSubItem(SUB_RANGE_ALL, R.drawable.msg_calendar2, "All Time");
            syncTimeRangeMenuLabels();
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
        cancelReloadTimeout();
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void cancelReloadTimeout() {
        if (reloadTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(reloadTimeoutRunnable);
            reloadTimeoutRunnable = null;
        }
    }

    private static final class AnalyticsBundle {
        @Nullable final EveAdminModels.ScopedExamAnalyticsBundle scopedBundle;
        final List<EveAdminModels.ExamAnalyticsItem> exams;
        final List<EveAdminModels.QuestionAnalyticsItem> questions;
        final List<EveAdminModels.WeakTopicItem> weakTopics;
        final List<EveAdminModels.QuestionQualityItem> questionQuality;

        AnalyticsBundle(
                @Nullable EveAdminModels.ScopedExamAnalyticsBundle scopedBundle,
                List<EveAdminModels.ExamAnalyticsItem> exams,
                List<EveAdminModels.QuestionAnalyticsItem> questions,
                List<EveAdminModels.WeakTopicItem> weakTopics,
                List<EveAdminModels.QuestionQualityItem> questionQuality) {
            this.scopedBundle = scopedBundle;
            this.exams = exams;
            this.questions = questions;
            this.weakTopics = weakTopics != null ? weakTopics : Collections.emptyList();
            this.questionQuality = questionQuality != null ? questionQuality : Collections.emptyList();
        }
    }

    private void syncTimeRangeMenuLabels() {
        if (range7dItem != null) {
            range7dItem.setText(selectedDays == 7 ? "\u2713 7 Days" : "7 Days");
        }
        if (range30dItem != null) {
            range30dItem.setText(selectedDays == 30 ? "\u2713 30 Days" : "30 Days");
        }
        if (rangeAllItem != null) {
            rangeAllItem.setText(selectedDays == 0 ? "\u2713 All Time" : "All Time");
        }
    }

    private String rangeLabelForDays(int days) {
        if (days == 7) return "7 Days";
        if (days == 30) return "30 Days";
        return "All Time";
    }

    private void selectDays(int nextDays) {
        if (selectedDays == nextDays) return;
        selectedDays = nextDays;
        syncTimeRangeMenuLabels();
        analytics = Collections.emptyList();
        loading = true;
        updateList();
        reload();
    }

    private void reload() {
        if (destroyed) return;
        final int requestDays = selectedDays;
        final int seq = ++reloadSeq;
        final String scopedExamId = selectedTopicExam != null ? selectedTopicExam.id : null;
        final boolean includeChildren = selectedTopicExam != null && TextUtils.isEmpty(selectedTopicExam.parentExamId);
        loading = analytics.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }
        cancelReloadTimeout();
        reloadTimeoutRunnable = () -> {
            reloadTimeoutRunnable = null;
            if (destroyed || seq != reloadSeq || !loading) return;
            loading = false;
            autoSync.markSynced();
            errorText = "Timed out loading analytics. Tap Retry.";
            if (simpleActionBar != null && analytics.isEmpty()) {
                simpleActionBar.setSubtitle("Unable to load");
            }
            updateList();
        };
        AndroidUtilities.runOnUIThread(reloadTimeoutRunnable, 30_000L);

        EveAdminRepository.ResultCallback<AnalyticsBundle> cb =
                new EveAdminRepository.ResultCallback<AnalyticsBundle>() {
                    @Override
                    public void onSuccess(AnalyticsBundle data) {
                        if (destroyed || seq != reloadSeq || requestDays != selectedDays) return;
                        cancelReloadTimeout();
                        loading = false;
                        errorText = "";
                        forbidden = false;
                        autoSync.markSynced();
                        scopedBundle = data != null ? data.scopedBundle : null;
                        List<EveAdminModels.ExamAnalyticsItem> sorted = (data != null && data.exams != null)
                                ? new ArrayList<>(data.exams)
                                : new ArrayList<>();
                        Collections.sort(sorted, new Comparator<EveAdminModels.ExamAnalyticsItem>() {
                            @Override
                            public int compare(EveAdminModels.ExamAnalyticsItem a, EveAdminModels.ExamAnalyticsItem b) {
                                int byAttempts = Integer.compare(b.attemptCount, a.attemptCount);
                                if (byAttempts != 0) return byAttempts;
                                return a.examName.compareToIgnoreCase(b.examName);
                            }
                        });
                        analytics = sorted;
                        questionAnalytics = (data != null && data.questions != null)
                                ? data.questions
                                : Collections.emptyList();
                        weakTopics = (data != null && data.weakTopics != null)
                                ? data.weakTopics
                                : Collections.emptyList();
                        questionQuality = (data != null && data.questionQuality != null)
                                ? data.questionQuality
                                : Collections.emptyList();
                        if (simpleActionBar != null) {
                            String title = selectedTopicExam != null
                                    ? ("Insights: " + EveAnimatedEmojiHelper.stripMarkupToPlainText(selectedTopicExam.examName))
                                    : "Exam & Score Analytics";
                            String countPart = selectedTopicExam != null
                                    ? ((scopedBundle != null ? scopedBundle.sampleCount : 0) + " attempts")
                                    : (analytics.size() + " exams");
                            EveAdminUiChrome.setHeaderTitleAndSubtitle(
                                    simpleActionBar,
                                    title,
                                    rangeLabelForDays(selectedDays) + " \u2022 " + countPart);
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed || seq != reloadSeq || requestDays != selectedDays) return;
                        cancelReloadTimeout();
                        loading = false;
                        forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                        autoSync.markSynced();
                        errorText = message != null && !message.trim().isEmpty()
                                ? message
                                : "Unable to load exam analytics.";
                        EveErrorReporter.reportAsyncFailure("EveAdminExamAnalyticsFragment", "loadAnalytics", errorText, httpStatus);
                        if (!analytics.isEmpty()) {
                            BulletinFactory.of(EveAdminExamAnalyticsFragment.this).createErrorBulletin(errorText).show();
                        }
                        if (simpleActionBar != null && analytics.isEmpty()) {
                            simpleActionBar.setSubtitle(forbidden ? "Permission required" : "Unable to load");
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.ScopedExamAnalyticsBundle examBundle =
                    repo.fetchExamAnalyticsScoped(token, scopedExamId, includeChildren, requestDays);
            List<EveAdminModels.QuestionAnalyticsItem> qList;
            try {
                qList = repo.fetchQuestionAnalytics(token, scopedExamId, includeChildren, requestDays);
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminExamAnalyticsFragment", "fetchQuestionAnalytics partial failure", t);
                qList = Collections.emptyList();
            }
            List<EveAdminModels.WeakTopicItem> topicsList;
            try {
                topicsList = repo.fetchWeakTopics(token, scopedExamId, includeChildren, requestDays);
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminExamAnalyticsFragment", "fetchWeakTopics partial failure", t);
                topicsList = Collections.emptyList();
            }
            List<EveAdminModels.QuestionQualityItem> qualList;
            try {
                qualList = repo.fetchQuestionQuality(token, scopedExamId, includeChildren, requestDays, 25);
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminExamAnalyticsFragment", "fetchQuestionQuality partial failure", t);
                qualList = Collections.emptyList();
            }
            List<EveAdminModels.ExamAnalyticsItem> safeItems = examBundle != null && examBundle.items != null
                    ? examBundle.items
                    : Collections.emptyList();
            repo.postSuccess(cb, new AnalyticsBundle(examBundle, safeItems, qList, topicsList, qualList));
        });
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && analytics.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState(
                        forbidden ? "Permission Required" : "Couldn't Load Exam Analytics",
                        forbidden ? "Your admin role does not include analytics permissions." : errorText,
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
                    R.drawable.eve_ic_fluent_retake,
                    forbidden ? "Permission Required" : "Retry Loading Analytics",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
            if (analytics.isEmpty()) {
                return;
            }
        }

        if (loading && analytics.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        int totalAttempts = scopedBundle != null && selectedTopicExam != null ? scopedBundle.attemptCount : 0;
        int activeExams = 0;
        double weightedScoreSum = 0.0;
        double weightedNormSum = 0.0;
        for (EveAdminModels.ExamAnalyticsItem item : analytics) {
            if (scopedBundle == null || selectedTopicExam == null) {
                totalAttempts += item.attemptCount;
            }
            if (item.attemptCount > 0) {
                activeExams++;
                weightedScoreSum += item.averageScore * item.attemptCount;
                weightedNormSum += item.avgNormalizedPct * item.attemptCount;
            }
        }
        double overallAvg = totalAttempts > 0 ? (weightedScoreSum / totalAttempts) : 0.0;
        double overallNormPct = scopedBundle != null && selectedTopicExam != null
                ? scopedBundle.avgNormalizedPct
                : (totalAttempts > 0 ? (weightedNormSum / totalAttempts) : 0.0);
        boolean isSingleLeafScope = selectedTopicExam != null && analytics.size() <= 1;

        items.add(UItem.asHeader(selectedTopicExam != null
                ? ("Scoped Performance (" + rangeLabelForDays(selectedDays) + ")")
                : "Overall Performance"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SUM_ATTEMPTS,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.eve_ic_fluent_overview,
                "Total Graded Attempts",
                "Counted student test submissions (" + rangeLabelForDays(selectedDays) + ")",
                String.valueOf(totalAttempts)));
        if (!isSingleLeafScope) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SUM_EXAMS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.settings_folders,
                    selectedTopicExam != null ? "Active Sub-Exams" : "Active Exams",
                    "Exams with recorded student attempts",
                    activeExams + " / " + analytics.size()));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SUM_AVG,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.eve_ic_fluent_review,
                "Overall Average Score",
                overallNormPct > 0.0
                        ? String.format(Locale.US, "Raw avg across %d attempts (%.1f%% normalized)", totalAttempts, overallNormPct)
                        : "Weighted across all counted attempts",
                String.format(Locale.US, "%.1f", overallAvg)));
        if (scopedBundle != null && !TextUtils.isEmpty(scopedBundle.declaredDifficultyLabel)) {
            String actualStr = !TextUtils.isEmpty(scopedBundle.difficultyBreakdownText)
                    ? scopedBundle.difficultyBreakdownText
                    : (scopedBundle.sampleCount > 0
                            ? String.format(Locale.US, "%.1f%% avg across %d attempts", scopedBundle.avgNormalizedPct, scopedBundle.sampleCount)
                            : "No graded attempts in window");
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SUM_DIFF_SUMMARY,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_bot,
                    "Difficulty: " + scopedBundle.declaredDifficultyLabel,
                    actualStr,
                    scopedBundle.sampleCount + " n"));
        }
        items.add(UItem.asShadow(null));

        if (!analytics.isEmpty() && !isSingleLeafScope) {
            items.add(UItem.asHeader("Attempts Chart (" + rangeLabelForDays(selectedDays) + ")"));
            items.add(EveAdminAttemptsBarChartView.Factory.of(ID_BAR_CHART, analytics, rangeLabelForDays(selectedDays)));
            items.add(UItem.asShadow(null));
        }

        List<EveAdminModels.ExamAnalyticsItem> visibleExams = getFilteredAnalytics();
        if (!isSingleLeafScope) {
            items.add(UItem.asHeader("Exam Breakdown (" + visibleExams.size() + ")"));
            if (visibleExams.isEmpty()) {
                items.add(UItem.asShadow(searchQuery.trim().isEmpty()
                        ? "No exam attempts recorded yet."
                        : "No exams matching \"" + searchQuery.trim() + "\"."));
            } else {
                for (int i = 0; i < visibleExams.size(); i++) {
                    EveAdminModels.ExamAnalyticsItem item = visibleExams.get(i);
                    String sub = String.format(Locale.US, "%s \u2022 %d attempts \u2022 Avg %.1f \u2022 High %.1f",
                            item.category, item.attemptCount, item.averageScore, item.highestScore);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_EXAM_ID + i,
                            item.attemptCount > 0 ? IconBackgroundColors.CYAN.top : IconBackgroundColors.GRAY.top,
                            item.attemptCount > 0 ? IconBackgroundColors.CYAN.bottom : IconBackgroundColors.GRAY.bottom,
                            R.drawable.msg_stats,
                            EveAnimatedEmojiHelper.decode(item.getScopedDisplayName(), null),
                            sub,
                            item.attemptCount > 0 ? String.format(Locale.US, "%.1f", item.highestScore) : "0"));
                }
                items.add(UItem.asShadow("Tap any exam to open its Exam Detail & Mock Tests hub."));
            }
        }

        List<EveAdminModels.QuestionAnalyticsItem> visibleQuestions = getFilteredQuestions();
        items.add(UItem.asHeader("Question Analytics (Hardest Questions)"));
        if (visibleQuestions.isEmpty()) {
            items.add(UItem.asShadow("No per-question analytics recorded yet."));
        } else {
            int maxQ = Math.min(25, visibleQuestions.size());
            for (int i = 0; i < maxQ; i++) {
                EveAdminModels.QuestionAnalyticsItem q = visibleQuestions.get(i);
                String qTitle = !TextUtils.isEmpty(q.questionText)
                        ? q.questionText
                        : ("Question #" + q.questionNumber);
                if (qTitle.length() > 70) {
                    qTitle = qTitle.substring(0, 67) + "...";
                }
                String qSub = String.format(Locale.US, "%s • Q%d • %d attempts • %.0f%% acc",
                        !TextUtils.isEmpty(q.examName) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(q.examName) : "Exam",
                        q.questionNumber, q.attempts, q.accuracy);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_QUESTION_ID + i,
                        q.wrongRate >= 50.0 ? IconBackgroundColors.RED.top : IconBackgroundColors.ORANGE.top,
                        q.wrongRate >= 50.0 ? IconBackgroundColors.RED.bottom : IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_info,
                        qTitle,
                        qSub,
                        String.format(Locale.US, "%.0f%% wrong", q.wrongRate)));
            }
            items.add(UItem.asShadow("Sorted by highest wrong rate across student attempts."));
        }

        List<EveAdminModels.WeakTopicItem> visibleTopics = getFilteredWeakTopics();
        items.add(UItem.asHeader("Weak Topics (Lowest Accuracy)"));
        String scopeLabel = selectedTopicExam != null
                ? EveAnimatedEmojiHelper.stripMarkupToPlainText(selectedTopicExam.examName)
                : "All Exams";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FILTER_TOPIC_EXAM,
                selectedTopicExam != null ? IconBackgroundColors.BLUE.top : IconBackgroundColors.PURPLE.top,
                selectedTopicExam != null ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.PURPLE.bottom,
                R.drawable.menu_tag_filter,
                "Exam Scope: " + scopeLabel,
                "Filter Weak Topics & Question Quality by specific exam",
                selectedTopicExam != null ? "Filtered" : "All"));
        if (visibleTopics.isEmpty()) {
            items.add(UItem.asShadow("No topic accuracy metrics recorded yet."));
        } else {
            int maxT = Math.min(10, visibleTopics.size());
            for (int i = 0; i < maxT; i++) {
                EveAdminModels.WeakTopicItem t = visibleTopics.get(i);
                IconBackgroundColors bg = t.accuracyPct < 50.0
                        ? IconBackgroundColors.RED
                        : (t.accuracyPct < 70.0 ? IconBackgroundColors.ORANGE : IconBackgroundColors.GREEN);
                String tSub = String.format(Locale.US, "%d answers • %d wrong • %.0fs avg time",
                        t.totalAnswers, t.wrongCount, t.avgTimeSeconds);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_WEAK_TOPIC_ID + i,
                        bg.top, bg.bottom,
                        R.drawable.msg_list,
                        t.topic,
                        tSub,
                        String.format(Locale.US, "%.1f%%", t.accuracyPct)));
            }
            items.add(UItem.asShadow("Topics ranked from lowest student accuracy to highest."));
        }

        List<EveAdminModels.QuestionQualityItem> visibleQuality = getFilteredQuality();
        items.add(UItem.asHeader("Question Quality & Anomalies"));
        if (visibleQuality.isEmpty()) {
            items.add(UItem.asShadow("No flagged or anomalous questions detected."));
        } else {
            int maxQual = Math.min(10, visibleQuality.size());
            for (int i = 0; i < maxQual; i++) {
                EveAdminModels.QuestionQualityItem qq = visibleQuality.get(i);
                String title = !TextUtils.isEmpty(qq.questionText) ? qq.questionText : ("Question " + qq.questionId);
                if (title.length() > 70) {
                    title = title.substring(0, 67) + "...";
                }
                StringBuilder subSb = new StringBuilder();
                if (!qq.flagsSummary.isEmpty()) subSb.append(qq.flagsSummary).append(" • ");
                subSb.append(String.format(Locale.US, "%d attempts • %.0fs avg", qq.attempts, qq.avgTimeSeconds));
                if (qq.openReportCount > 0) subSb.append(" • ").append(qq.openReportCount).append(" open flags");
                IconBackgroundColors qBg = qq.openReportCount > 0 || qq.errorRatePct >= 65.0
                        ? IconBackgroundColors.RED
                        : IconBackgroundColors.ORANGE;
                String badge = qq.openReportCount > 0
                        ? (qq.openReportCount + " flags")
                        : String.format(Locale.US, "%.0f%% err", qq.errorRatePct);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_QUALITY_ID + i,
                        qBg.top, qBg.bottom,
                        qq.openReportCount > 0 ? R.drawable.msg_report : R.drawable.msg_warning,
                        title,
                        subSb.toString(),
                        badge));
            }
            items.add(UItem.asShadow("Combines student reports, high wrong rates, skip spikes & timing anomalies. Tap any question to edit."));
        }
    }

    private List<EveAdminModels.WeakTopicItem> getFilteredWeakTopics() {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return weakTopics;
        List<EveAdminModels.WeakTopicItem> out = new ArrayList<>();
        for (EveAdminModels.WeakTopicItem item : weakTopics) {
            if (item.topic.toLowerCase(Locale.US).contains(q)) {
                out.add(item);
            }
        }
        return out;
    }

    private List<EveAdminModels.QuestionQualityItem> getFilteredQuality() {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return questionQuality;
        List<EveAdminModels.QuestionQualityItem> out = new ArrayList<>();
        for (EveAdminModels.QuestionQualityItem item : questionQuality) {
            if (item.questionText.toLowerCase(Locale.US).contains(q)
                    || item.topic.toLowerCase(Locale.US).contains(q)
                    || item.flagsSummary.toLowerCase(Locale.US).contains(q)) {
                out.add(item);
            }
        }
        return out;
    }

    private List<EveAdminModels.ExamAnalyticsItem> getFilteredAnalytics() {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return analytics;
        List<EveAdminModels.ExamAnalyticsItem> out = new ArrayList<>();
        for (EveAdminModels.ExamAnalyticsItem item : analytics) {
            if (item.examName.toLowerCase(Locale.US).contains(q)
                    || EveAnimatedEmojiHelper.stripMarkupToPlainText(item.examName).toLowerCase(Locale.US).contains(q)
                    || item.category.toLowerCase(Locale.US).contains(q)) {
                out.add(item);
            }
        }
        return out;
    }

    private List<EveAdminModels.QuestionAnalyticsItem> getFilteredQuestions() {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return questionAnalytics;
        List<EveAdminModels.QuestionAnalyticsItem> out = new ArrayList<>();
        for (EveAdminModels.QuestionAnalyticsItem item : questionAnalytics) {
            if (item.questionText.toLowerCase(Locale.US).contains(q)
                    || item.examName.toLowerCase(Locale.US).contains(q)
                    || item.topic.toLowerCase(Locale.US).contains(q)) {
                out.add(item);
            }
        }
        return out;
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_FILTER_TOPIC_EXAM) {
            if (selectedTopicExam != null && view != null) {
                ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                        ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
                options.add(R.drawable.menu_tag_filter, "Change Exam Filter", this::openTopicExamPicker);
                options.add(R.drawable.msg_reset, "Show All Exams", () -> {
                    selectedTopicExam = null;
                    updateList();
                    reload();
                });
                options.show();
            } else {
                openTopicExamPicker();
            }
            return;
        }
        if (item.id >= BASE_QUALITY_ID) {
            int qIdx = item.id - BASE_QUALITY_ID;
            List<EveAdminModels.QuestionQualityItem> visibleQual = getFilteredQuality();
            if (qIdx >= 0 && qIdx < visibleQual.size()) {
                openQualityQuestionEditor(visibleQual.get(qIdx));
            }
            return;
        }
        int idx = item.id - BASE_EXAM_ID;
        List<EveAdminModels.ExamAnalyticsItem> visible = getFilteredAnalytics();
        if (idx >= 0 && idx < visible.size()) {
            openExamDetail(visible.get(idx));
        }
    }

    private void openTopicExamPicker() {
        EveAdminModels.DashboardSnapshot snap = repo.getCachedSnapshot();
        List<EveAdminModels.AdminExamItem> exams = snap != null ? snap.exams : null;
        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPickerFragment(
                "Filter Analytics by Exam",
                "Scope Weak Topics & Question Quality",
                "analytics_weak_topic_exam_id",
                exams,
                (picker, picked, all) -> {
                    selectedTopicExam = picked;
                    picker.finishFragment();
                    updateList();
                    reload();
                }));
    }

    private void openQualityQuestionEditor(EveAdminModels.QuestionQualityItem qq) {
        if (openingExam || destroyed || qq == null || TextUtils.isEmpty(qq.questionId)) return;
        openingExam = true;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Loading question for edit...").show();

        EveAdminModels.AdminExamItem cachedExam = findExamById(qq.examId);
        if (cachedExam != null) {
            loadQuestionAndPresentEditor(cachedExam, qq.questionId);
            return;
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed) {
                    openingExam = false;
                    return;
                }
                EveAdminModels.AdminExamItem matched = null;
                if (data != null && data.exams != null) {
                    for (EveAdminModels.AdminExamItem ex : data.exams) {
                        if (ex != null && qq.examId.equals(ex.id)) {
                            matched = ex;
                            break;
                        }
                    }
                }
                if (matched == null && data != null && data.exams != null && !data.exams.isEmpty()) {
                    String prefixId = qq.examId.contains("__") ? qq.examId.substring(0, qq.examId.indexOf("__")) : qq.examId;
                    for (EveAdminModels.AdminExamItem ex : data.exams) {
                        if (ex != null && prefixId.equals(ex.id)) {
                            matched = ex;
                            break;
                        }
                    }
                }
                if (matched == null) {
                    openingExam = false;
                    BulletinFactory.of(EveAdminExamAnalyticsFragment.this)
                            .createErrorBulletin("Parent exam not found for this question.").show();
                    return;
                }
                loadQuestionAndPresentEditor(matched, qq.questionId);
            }

            @Override
            public void onError(String message, int httpStatus) {
                openingExam = false;
                if (!destroyed) {
                    BulletinFactory.of(EveAdminExamAnalyticsFragment.this).createErrorBulletin(message).show();
                }
            }
        });
    }

    @Nullable
    private EveAdminModels.AdminExamItem findExamById(String rawExamId) {
        if (TextUtils.isEmpty(rawExamId)) return null;
        String baseId = rawExamId.contains("__") ? rawExamId.substring(0, rawExamId.indexOf("__")) : rawExamId;
        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null && cached.exams != null) {
            for (EveAdminModels.AdminExamItem ex : cached.exams) {
                if (ex != null && (rawExamId.equals(ex.id) || baseId.equals(ex.id))) return ex;
            }
        }
        EveAdminRepository.ExamsCatalogData cat = repo.getCachedExamsCatalog();
        if (cat != null && cat.exams != null) {
            for (EveAdminModels.AdminExamItem ex : cat.exams) {
                if (ex != null && (rawExamId.equals(ex.id) || baseId.equals(ex.id))) return ex;
            }
        }
        return null;
    }

    private void loadQuestionAndPresentEditor(EveAdminModels.AdminExamItem parentExam, String questionId) {
        EveAdminRepository.ResultCallback<EveAdminModels.AdminQuestionItem> qCb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AdminQuestionItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.AdminQuestionItem q) {
                        openingExam = false;
                        if (destroyed) return;
                        if (q == null) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminExamAnalyticsFragment.this,
                                    new EveAdminQuestionsFragment(parentExam));
                            return;
                        }
                        EveAdminUiChrome.safePresentFragment(
                                EveAdminExamAnalyticsFragment.this,
                                new EveAdminQuestionEditorFragment(parentExam, q, null, EveAdminExamAnalyticsFragment.this::reload));
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        openingExam = false;
                        if (!destroyed) {
                            BulletinFactory.of(EveAdminExamAnalyticsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Unable to load question.").show();
                        }
                    }
                };
        repo.runWithAdminToken(qCb, token -> {
            EveAdminModels.AdminQuestionItem q = repo.fetchQuestionById(token, questionId);
            repo.postSuccess(qCb, q);
        });
    }

    private void openExamDetail(EveAdminModels.ExamAnalyticsItem analyticsItem) {
        if (openingExam || destroyed || analyticsItem == null) return;

        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null) {
            for (EveAdminModels.AdminExamItem ex : cached.exams) {
                if (analyticsItem.examId.equals(ex.id)) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(ex, cached.generatedTests, this::reload));
                    return;
                }
            }
        }

        openingExam = true;
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                openingExam = false;
                if (destroyed || data == null) return;
                for (EveAdminModels.AdminExamItem ex : data.exams) {
                    if (analyticsItem.examId.equals(ex.id)) {
                        EveAdminUiChrome.safePresentFragment(
                                EveAdminExamAnalyticsFragment.this,
                                new EveAdminExamDetailFragment(ex, data.generatedTests, EveAdminExamAnalyticsFragment.this::reload));
                        return;
                    }
                }
                BulletinFactory.of(EveAdminExamAnalyticsFragment.this)
                        .createErrorBulletin("Exam record no longer exists.").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                openingExam = false;
                if (!destroyed) {
                    BulletinFactory.of(EveAdminExamAnalyticsFragment.this).createErrorBulletin(message).show();
                }
            }
        });
    }
}
