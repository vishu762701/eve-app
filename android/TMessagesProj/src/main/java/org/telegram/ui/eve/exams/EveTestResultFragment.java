/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.RadioColorCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Telegram Settings-style full-width 3-card Result Hub (Card 1: {@code Overview}, {@code Review},
 * {@code Leaderboard}; Card 2: standalone {@code View Result PDF}; Card 3: standalone {@code Retake Test})
 * plus dedicated full-width sub-screens for Overview, Review, and Leaderboard.
 */
public class EveTestResultFragment extends BaseFragment {

    public static final int MODE_HUB = 0;
    public static final int MODE_OVERVIEW = 1;
    public static final int MODE_REVIEW = 2;
    public static final int MODE_LEADERBOARD = 3;

    private static final int FILTER_ALL = 0;
    private static final int FILTER_CORRECT = 1;
    private static final int FILTER_WRONG = 2;
    private static final int FILTER_SKIPPED = 3;
    private static final int FILTER_FAST_WRONG = 4;
    private static final int FILTER_SLOW_CORRECT = 5;

    private static final int MENU_TOGGLE_LANG = 1;
    private static final int MENU_MORE = 2;
    private static final int SUB_VIEW_FULL_LEADERBOARD = 101;

    private static final int ID_HERO_CARD = 100;
    private static final int ID_STATISTICS_SECTION = 110;
    private static final int ID_STANDING_SECTION = 120;
    private static final int ID_CUTOFF_VERDICT = 130;
    private static final int ID_ANALYTICS_SECTION = 140;
    private static final int ID_TOPIC_ACCURACY_CARD = 142;
    private static final int ID_TIME_INSIGHTS_CARD = 143;
    private static final int ID_REATTEMPT_WRONG_CARD = 144;
    private static final int ID_WEAK_TOPIC_PRACTICE = 145;

    static final int ID_HUB_OVERVIEW = 171;
    static final int ID_HUB_REVIEW = 172;
    static final int ID_HUB_LEADERBOARD = 173;
    static final int ID_HUB_DOWNLOAD_PDF = 174;
    static final int ID_HUB_RETAKE = 175;

    private static final int ID_REVIEW_PALETTE = 200;
    private static final int ID_REVIEW_FILTERS = 210;
    private static final int ID_ANSWER_CHANGES_CARD = 146;
    private static final int ID_TOGGLE_LANG_ROW = 220;
    private static final int ID_TOGGLE_HIDE_ANSWERS_ROW = 221;

    private static final int ID_LB_HERO = 300;

    private static final int BASE_ANSWER_ID = 1000;

    private static final String[] CUTOFF_CATEGORIES = new String[] {
            "General", "EWS", "OBC (NCL)", "MBC (NCL)", "SC", "ST", "PwD"
    };
    private static final String[] OPTION_LETTERS = new String[] { "A", "B", "C", "D" };

    public static final class CutoffEvaluation {
        public final boolean hasCutoff;
        public final boolean cleared;
        public final boolean calibrating;
        public final boolean isDynamic;
        public final boolean estimated;
        public final boolean insufficientData;
        public final int sampleCount;
        public final String category;
        public final String label;

        public CutoffEvaluation(boolean hasCutoff, boolean cleared, String category, String label) {
            this(hasCutoff, cleared, false, false, false, false, -1, category, label);
        }

        public CutoffEvaluation(
                boolean hasCutoff,
                boolean cleared,
                boolean isDynamic,
                boolean calibrating,
                String category,
                String label) {
            this(hasCutoff, cleared, isDynamic, calibrating, isDynamic, false, -1, category, label);
        }

        public CutoffEvaluation(
                boolean hasCutoff,
                boolean cleared,
                boolean isDynamic,
                boolean calibrating,
                boolean estimated,
                boolean insufficientData,
                int sampleCount,
                String category,
                String label) {
            this.hasCutoff = hasCutoff;
            this.cleared = cleared;
            this.isDynamic = isDynamic;
            this.calibrating = calibrating;
            this.estimated = estimated;
            this.insufficientData = insufficientData;
            this.sampleCount = sampleCount;
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.label = label != null ? label : "";
        }
    }

    public static CutoffEvaluation evaluateCutoffStatus(double score, String studentCategory, Double cutoff) {
        String cat = studentCategory != null && !studentCategory.trim().isEmpty() ? studentCategory.trim() : "General";
        if (cutoff == null || Double.isNaN(cutoff) || Double.isInfinite(cutoff) || cutoff < 0) {
            return new CutoffEvaluation(false, false, cat, "");
        }
        double diff = score - cutoff;
        boolean cleared = diff >= -1e-6;
        String diffStr = formatScore(Math.abs(diff));
        String label = cleared
                ? ("Cleared " + cat + " Cutoff (+" + diffStr + ")")
                : ("Below " + cat + " Cutoff (-" + diffStr + ")");
        return new CutoffEvaluation(true, cleared, false, false, cat, label);
    }

    public static CutoffEvaluation evaluateCutoffStatus(
            double score,
            String studentCategory,
            Double cutoff,
            boolean isDynamic,
            boolean calibrating) {
        String cat = studentCategory != null && !studentCategory.trim().isEmpty() ? studentCategory.trim() : "General";
        if (cutoff == null || Double.isNaN(cutoff) || Double.isInfinite(cutoff) || cutoff < 0) {
            if (isDynamic && calibrating) {
                return new CutoffEvaluation(true, false, true, true, cat, "Auto Cutoff (" + cat + "): Calibrating");
            }
            return new CutoffEvaluation(false, false, isDynamic, false, cat, "");
        }
        double diff = score - cutoff;
        boolean cleared = diff >= -1e-6;
        String diffStr = formatScore(Math.abs(diff));
        String prefix = isDynamic ? "Auto Cutoff" : "Target Cutoff";
        String label = cleared
                ? (prefix + " (" + cat + ") \u2022 Qualified (+" + diffStr + ")")
                : (prefix + " (" + cat + ") \u2022 Below (-" + diffStr + ")");
        return new CutoffEvaluation(true, cleared, isDynamic, false, cat, label);
    }

    private final int mode;
    private final EveExamModels.ExamSummary exam;
    private final EveExamModels.GeneratedTestSummary test;
    private final String attemptKey;
    private final EveExamModels.AttemptResult result;

    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    @Nullable private SimpleActionBarMenuItem langMenuItem;

    private boolean preferHindi = safeIsHindiSelected();
    private int currentFilter = FILTER_ALL;
    private String topicFilter = "";
    private boolean loadingReattemptDrill = false;
    private int focusedReviewIndex = 0;
    private String selectedCutoffCategory = resolveInitialCategory();
    private String rankText = "";
    private EveExamModels.LeaderboardStats leaderboardStats;
    private List<EveExamModels.AttemptResult> historyList = Collections.emptyList();
    private List<EveExamModels.GeneratedTestSummary> examTests = Collections.emptyList();
    private boolean destroyed = false;
    private final Set<String> expandedExplanations = new HashSet<>();
    private boolean hideAnswersInReview = false;
    private final Set<String> revealedInReview = new HashSet<>();
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadRankBanner);

    private static boolean safeIsHindiSelected() {
        try {
            return EveExamRepository.getInstance().isHindiPreferred();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String resolveInitialCategory() {
        try {
            EveUserProfile profile = EveAuthManager.getInstance().getCachedProfile();
            if (profile != null && !TextUtils.isEmpty(profile.category)) {
                return profile.category.trim();
            }
        } catch (Throwable ignored) {
            FileLog.e("EveTestResult: profile category lookup failed", ignored);
        }
        return "General";
    }

    public EveTestResultFragment(
            EveExamModels.ExamSummary exam,
            EveExamModels.GeneratedTestSummary test,
            String attemptKey,
            EveExamModels.AttemptResult result) {
        this(MODE_HUB, exam, test, attemptKey, result, null, "", FILTER_ALL, null, null);
    }

    public EveTestResultFragment(
            int mode,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            @Nullable String attemptKey,
            @Nullable EveExamModels.AttemptResult result,
            @Nullable EveExamModels.LeaderboardStats initialLeaderboardStats) {
        this(mode, exam, test, attemptKey, result, initialLeaderboardStats, "", FILTER_ALL, null, null);
    }

    private EveTestResultFragment(
            int mode,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            @Nullable String attemptKey,
            @Nullable EveExamModels.AttemptResult result,
            @Nullable EveExamModels.LeaderboardStats initialLeaderboardStats,
            @Nullable String initialTopicFilter,
            int initialReviewFilter,
            @Nullable List<EveExamModels.AttemptResult> initialHistoryList,
            @Nullable List<EveExamModels.GeneratedTestSummary> initialExamTests) {
        this.mode = (mode >= MODE_HUB && mode <= MODE_LEADERBOARD) ? mode : MODE_HUB;
        this.exam = exam;
        this.test = test;
        this.attemptKey = attemptKey != null && !attemptKey.isEmpty()
                ? attemptKey
                : (result != null ? result.examId : "");
        this.result = result;
        this.leaderboardStats = initialLeaderboardStats;
        this.topicFilter = initialTopicFilter != null ? initialTopicFilter.trim() : "";
        this.currentFilter = (initialReviewFilter >= FILTER_ALL && initialReviewFilter <= FILTER_SLOW_CORRECT)
                ? initialReviewFilter
                : FILTER_ALL;
        if (initialHistoryList != null && !initialHistoryList.isEmpty()) {
            this.historyList = new ArrayList<>(initialHistoryList);
        }
        if (initialExamTests != null && !initialExamTests.isEmpty()) {
            this.examTests = new ArrayList<>(initialExamTests);
        }
    }

    public int getMode() {
        return mode;
    }

    public boolean isHubMode() {
        return mode == MODE_HUB;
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

        String rawExamName = result != null && !result.examName.isEmpty() ? result.examName : "Test Result";
        CharSequence title;
        CharSequence sub;
        if (mode == MODE_OVERVIEW) {
            title = "Overview";
            sub = EveAnimatedEmojiHelper.decode(
                    rawExamName, simpleActionBar != null ? simpleActionBar.getTitleFontMetricsInt() : null);
        } else if (mode == MODE_REVIEW) {
            title = "Review";
            sub = EveAnimatedEmojiHelper.decode(
                    rawExamName, simpleActionBar != null ? simpleActionBar.getTitleFontMetricsInt() : null);
        } else if (mode == MODE_LEADERBOARD) {
            title = LocaleController.getString(R.string.EveLeaderboard);
            sub = EveAnimatedEmojiHelper.decode(
                    rawExamName, simpleActionBar != null ? simpleActionBar.getTitleFontMetricsInt() : null);
        } else {
            title = EveAnimatedEmojiHelper.decode(
                    rawExamName, simpleActionBar != null ? simpleActionBar.getTitleFontMetricsInt() : null);
            sub = result != null
                    ? (LocaleController.getString(R.string.EveScore) + ": "
                            + formatScore(result.score) + " / " + formatScore(result.getScoreDenominator()))
                    : null;
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                title,
                sub,
                true,
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_TOGGLE_LANG) {
                            toggleResultLanguage();
                        } else if (id == SUB_VIEW_FULL_LEADERBOARD) {
                            openLeaderboard();
                        }
                    }
                },
                this::onThemeColorsUpdated
        );
        listView = chrome.listView;

        langMenuItem = null;
        if (simpleActionBar != null) {
            if (mode == MODE_REVIEW) {
                EveExamModels.ExamSummary resolved = resolveExamSummary();
                boolean hasHindi = hasAnyHindiAnswer() || (resolved != null && resolved.isBilingual());
                if (hasHindi) {
                    SimpleActionBarMenu menu = simpleActionBar.createMenu();
                    langMenuItem = menu.addItem(MENU_TOGGLE_LANG, R.drawable.msg_translate, getResourceProvider());
                    langMenuItem.setVisibility(View.VISIBLE);
                }
            } else if (mode == MODE_LEADERBOARD && isLeaderboardEnabled()) {
                SimpleActionBarMenu menu = simpleActionBar.createMenu();
                SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
                moreItem.addSubItem(SUB_VIEW_FULL_LEADERBOARD, R.drawable.msg_stats, "View Full Leaderboard");
            }
        }

        if (historyList.isEmpty() && (mode == MODE_HUB || mode == MODE_OVERVIEW)) {
            try {
                historyList = EveExamRepository.getInstance().getCachedAttemptHistory();
            } catch (Throwable ignored) {
                FileLog.e("EveTestResult: failed to load cached attempt history", ignored);
            }
        }
        if (examTests.isEmpty() && (mode == MODE_HUB || mode == MODE_OVERVIEW)) {
            String srcExamId = resolveSourceExamId();
            if (!TextUtils.isEmpty(srcExamId)) {
                try {
                    List<EveExamModels.GeneratedTestSummary> cachedTests =
                            EveExamRepository.getInstance().getCachedTestsForExam(srcExamId);
                    if (cachedTests != null && !cachedTests.isEmpty()) {
                        examTests = cachedTests;
                    }
                } catch (Throwable ignored) {
                    FileLog.e("EveTestResult: failed to load cached exam tests", ignored);
                }
            }
        }

        fragmentView = chrome.rootView;
        if (result != null && mode != MODE_REVIEW) {
            initialRefreshGate.scheduleAfterCreate(this);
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
        boolean latestHindi = safeIsHindiSelected();
        if (latestHindi != preferHindi) {
            preferHindi = latestHindi;
            updateList();
        }
    }

    private void onThemeColorsUpdated() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.notifyDataSetChanged();
        }
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void loadRankBanner() {
        if (TextUtils.isEmpty(attemptKey) || result == null || mode == MODE_REVIEW) {
            return;
        }
        if (leaderboardStats == null) {
            rankText = LocaleController.getString(R.string.EveYourRank) + ": Loading...";
            updateList();
        }
        EveExamRepository.getInstance().loadLeaderboard(attemptKey, (bundle, err) -> {
            if (destroyed) return;
            if (bundle != null) {
                leaderboardStats = bundle.stats;
            }
            if (leaderboardStats == null || leaderboardStats.myRank == null) {
                rankText = "";
            } else {
                String pct = leaderboardStats.myPercentile != null
                        ? String.format(Locale.US, " \u2022 %.1f%%ile", leaderboardStats.myPercentile)
                        : "";
                rankText = LocaleController.getString(R.string.EveYourRank)
                        + ": #" + leaderboardStats.myRank + " / " + leaderboardStats.participants
                        + pct
                        + " (Topper: " + formatScore(leaderboardStats.topperScore) + ")";
            }
            updateList();
        });
        if (mode == MODE_HUB || mode == MODE_OVERVIEW) {
            if (historyList.isEmpty()) {
                EveExamRepository.getInstance().loadAttemptHistory((list, err) -> {
                    if (destroyed) return;
                    if (list != null && !list.isEmpty()) {
                        historyList = list;
                        updateList();
                    }
                });
            }
            String srcExamId = resolveSourceExamId();
            if (!TextUtils.isEmpty(srcExamId) && examTests.isEmpty()) {
                EveExamRepository.getInstance().loadTestsForExam(srcExamId, (loaded, err) -> {
                    if (destroyed) return;
                    if (loaded != null && !loaded.isEmpty()) {
                        examTests = loaded;
                        updateList();
                    }
                });
            }
        }
    }

    @NonNull
    private String resolveSourceExamId() {
        if (exam != null && !TextUtils.isEmpty(exam.id)) {
            return exam.id.trim();
        }
        if (!TextUtils.isEmpty(attemptKey)) {
            int sep = attemptKey.indexOf("__");
            return sep > 0 ? attemptKey.substring(0, sep).trim() : attemptKey.trim();
        }
        if (result != null && !TextUtils.isEmpty(result.examId)) {
            int sep = result.examId.indexOf("__");
            return sep > 0 ? result.examId.substring(0, sep).trim() : result.examId.trim();
        }
        return "";
    }

    public static final class WeakTopicPracticeTarget {
        public final String topicName;
        public final int accuracyPercent;
        public final EveExamModels.GeneratedTestSummary test;

        public WeakTopicPracticeTarget(
                String topicName,
                int accuracyPercent,
                EveExamModels.GeneratedTestSummary test) {
            this.topicName = topicName != null ? topicName : "";
            this.accuracyPercent = Math.max(0, accuracyPercent);
            this.test = test;
        }
    }

    @Nullable
    public static WeakTopicPracticeTarget findWeakestPracticeTarget(
            @Nullable EveExamModels.AttemptResult result,
            @Nullable List<EveExamModels.GeneratedTestSummary> examTests) {
        if (result == null || result.answers == null || result.answers.isEmpty()
                || examTests == null || examTests.isEmpty()) {
            return null;
        }
        List<EveResultDetailFragment.TopicBreakdown> breakdowns =
                EveResultDetailFragment.buildTopicBreakdowns(result.answers);
        if (breakdowns.isEmpty()) {
            return null;
        }
        List<EveResultDetailFragment.TopicBreakdown> sorted = new ArrayList<>(breakdowns);
        Collections.sort(sorted, (a, b) -> {
            int accCmp = Integer.compare(a.accuracyPercent, b.accuracyPercent);
            if (accCmp != 0) return accCmp;
            return Integer.compare(b.wrongCount, a.wrongCount);
        });
        for (EveResultDetailFragment.TopicBreakdown tb : sorted) {
            if (tb == null || tb.accuracyPercent >= 75 || TextUtils.isEmpty(tb.topic)) {
                continue;
            }
            String weakLower = tb.topic.trim().toLowerCase(Locale.US);
            for (EveExamModels.GeneratedTestSummary t : examTests) {
                if (t == null || !t.isLive() || !t.isTopicWise()) continue;
                String tTopic = EveExamTestsFragment.resolveCleanTopicName(t).toLowerCase(Locale.US);
                String tTitle = t.getDisplayTitle().toLowerCase(Locale.US);
                if (tTopic.equals(weakLower) || tTitle.equals(weakLower) || tTitle.contains(weakLower) || weakLower.contains(tTopic)) {
                    return new WeakTopicPracticeTarget(tb.topic.trim(), tb.accuracyPercent, t);
                }
            }
        }
        return null;
    }

    @Nullable
    public static String buildRankPredictionTitle(@Nullable EveExamModels.LeaderboardStats stats) {
        if (stats == null || stats.myRank == null || stats.participants < 2) {
            return null;
        }
        String pct = stats.myPercentile != null
                ? String.format(Locale.US, " \u2022 %.1f%%ile", stats.myPercentile)
                : "";
        return "Predicted Rank #" + stats.myRank + " / " + stats.participants + pct;
    }

    @NonNull
    public static String buildRankPredictionSubtitle(@NonNull EveExamModels.LeaderboardStats stats, double myScore) {
        double gap = Math.max(0.0, stats.topperScore - myScore);
        String gapLabel = gap <= 1e-6
                ? "Topper Score!"
                : (formatScore(gap) + " behind Topper (" + formatScore(stats.topperScore) + ")");
        return gapLabel + " \u2022 Avg: " + formatScore(stats.averageScore);
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void updateListPreservingScroll() {
        if (listView == null || listView.adapter == null) {
            return;
        }
        RecyclerView.LayoutManager lm = listView.getLayoutManager();
        int firstPos = RecyclerView.NO_POSITION;
        int offset = 0;
        if (lm instanceof LinearLayoutManager) {
            LinearLayoutManager llm = (LinearLayoutManager) lm;
            firstPos = llm.findFirstVisibleItemPosition();
            View firstChild = firstPos >= 0 ? llm.findViewByPosition(firstPos) : null;
            offset = firstChild != null ? firstChild.getTop() : 0;
        }
        listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        if (firstPos != RecyclerView.NO_POSITION && lm instanceof LinearLayoutManager) {
            final int restorePos = firstPos;
            final int restoreOffset = offset;
            final LinearLayoutManager llm = (LinearLayoutManager) lm;
            listView.post(() -> {
                if (!destroyed) {
                    llm.scrollToPositionWithOffset(restorePos, restoreOffset);
                }
            });
        }
    }

    private boolean hasAnyHindiAnswer() {
        if (result == null || result.answers == null) {
            return false;
        }
        for (EveExamModels.AttemptAnswerReview ans : result.answers) {
            if (ans != null && ans.hasHindiVariant()) {
                return true;
            }
        }
        return false;
    }

    public void toggleResultLanguage() {
        preferHindi = !preferHindi;
        try {
            EveExamRepository.getInstance().setPreferredTestLanguage(preferHindi ? "hindi" : "english");
        } catch (Throwable ignored) {
            FileLog.e("EveTestResult: failed to persist preferred test language", ignored);
        }
        updateListPreservingScroll();
        BulletinFactory.of(EveTestResultFragment.this)
                .createSimpleBulletin(R.raw.info, preferHindi ? "Switched to Hindi" : "Switched to English")
                .show();
    }

    @Nullable
    private EveExamModels.ExamSummary resolveExamSummary() {
        if (exam != null) {
            return exam;
        }
        try {
            EveExamModels.ExamSummary resolvedExam = EveExamRepository.getInstance().findExamSummary(attemptKey);
            if (resolvedExam == null && result != null && !TextUtils.isEmpty(result.examId)) {
                resolvedExam = EveExamRepository.getInstance().findExamSummary(result.examId);
            }
            return resolvedExam;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    public static Double resolveCutoffForStudent(
            @Nullable EveExamModels.ExamSummary resolvedExam,
            @Nullable EveExamModels.LeaderboardStats stats,
            @Nullable String studentCategory) {
        String cat = studentCategory != null && !studentCategory.trim().isEmpty() ? studentCategory.trim() : "General";
        Double manual = resolvedExam != null ? resolvedExam.getCutoffForCategory(cat) : null;
        if (manual != null) {
            return manual;
        }
        return stats != null ? stats.getCutoffForCategory(cat) : null;
    }

    private CutoffEvaluation resolveCutoffEvaluationForCategory(@Nullable String category) {
        if (result == null) {
            return new CutoffEvaluation(false, false, "General", "");
        }
        String cat = category != null && !category.trim().isEmpty()
                ? org.telegram.ui.eve.auth.EveUserProfile.normalizeCategory(category)
                : "General";
        EveExamModels.ExamSummary resolvedExam = resolveExamSummary();
        Double manual = resolvedExam != null ? resolvedExam.getCutoffForCategory(cat) : null;
        if (manual != null) {
            double diff = result.score - manual;
            boolean cleared = diff >= -1e-6;
            String diffStr = formatScore(Math.abs(diff));
            String lbl = cleared
                    ? ("Manual Cutoff (" + cat + ") \u2022 Qualified (+" + diffStr + ")")
                    : ("Manual Cutoff (" + cat + ") \u2022 Below (-" + diffStr + ")");
            return new CutoffEvaluation(true, cleared, false, false, false, false, -1, cat, lbl);
        }
        Double dynamic = leaderboardStats != null ? leaderboardStats.getCutoffForCategory(cat) : null;
        int sampleCnt = leaderboardStats != null ? leaderboardStats.getCategorySampleCount(cat) : -1;
        boolean insData = leaderboardStats != null && leaderboardStats.isCategoryInsufficientData(cat);
        boolean isEst = leaderboardStats != null && (leaderboardStats.estimated
                || "auto".equalsIgnoreCase(leaderboardStats.cutoffMode)
                || "smart_auto".equalsIgnoreCase(leaderboardStats.cutoffSource));
        int minSample = leaderboardStats != null ? leaderboardStats.autoCutoffMinSample : 30;
        if (dynamic == null && (insData || leaderboardStats == null || leaderboardStats.calibrating)) {
            String msg = "Insufficient data"
                    + (sampleCnt >= 0 ? (" (" + sampleCnt + "/" + minSample + " attempts)") : (" (<" + minSample + " attempts)"));
            return new CutoffEvaluation(true, false, true, true, true, true, sampleCnt, cat, msg);
        }
        if (dynamic != null && isEst) {
            double diff = result.score - dynamic;
            boolean cleared = diff >= -1e-6;
            String diffStr = formatScore(Math.abs(diff));
            String estTag = sampleCnt >= 0 ? ("Estimated (" + sampleCnt + " attempts)") : "Estimated";
            String lbl = cleared
                    ? (estTag + " (" + cat + ") \u2022 Qualified (+" + diffStr + ")")
                    : (estTag + " (" + cat + ") \u2022 Below (-" + diffStr + ")");
            return new CutoffEvaluation(true, cleared, true, false, true, insData, sampleCnt, cat, lbl);
        }
        boolean calibrating = leaderboardStats == null || leaderboardStats.calibrating || leaderboardStats.participants < 3;
        return evaluateCutoffStatus(result.score, cat, dynamic, true, calibrating);
    }

    @Nullable
    private Double resolveRequiredCutoffValue(@Nullable String category) {
        return resolveCutoffForStudent(resolveExamSummary(), leaderboardStats, category);
    }

    public void exportResultPdf() {
        if (result == null) return;
        EveUserProfile profile = EveAuthManager.getInstance().getCachedProfile();
        String studentName = profile != null && !TextUtils.isEmpty(profile.displayName)
                ? profile.displayName
                : (!TextUtils.isEmpty(result.displayName) ? result.displayName : "Student");
        CutoffEvaluation eval = resolveCutoffEvaluationForCategory(selectedCutoffCategory);
        EvePdfHelper.generateAndExportResultPdf(this, result, studentName, eval.category, eval.label, preferHindi);
    }

    private void showCategoryCutoffPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        List<String> dynamicCats = new ArrayList<>();
        for (String base : CUTOFF_CATEGORIES) {
            dynamicCats.add(base);
        }
        EveExamModels.ExamSummary resolvedExam = resolveExamSummary();
        if (resolvedExam != null) {
            appendUniqueKeys(dynamicCats, resolvedExam.cutoffs);
            appendUniqueKeys(dynamicCats, resolvedExam.officialCutoffs);
        }
        if (leaderboardStats != null) {
            appendUniqueKeys(dynamicCats, leaderboardStats.dynamicCutoffs);
            appendUniqueKeys(dynamicCats, leaderboardStats.officialCutoffs);
        }
        final String[] options = dynamicCats.toArray(new String[0]);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle("Inspect Category Cutoff");
        builder.setItems(options, (d, which) -> {
            if (which >= 0 && which < options.length) {
                selectedCutoffCategory = options[which];
                updateList();
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private static void appendUniqueKeys(@NonNull List<String> dest, @Nullable java.util.Map<String, Double> src) {
        if (src == null || src.isEmpty()) return;
        for (String k : src.keySet()) {
            if (k == null || k.trim().isEmpty()) continue;
            String clean = "OBC".equalsIgnoreCase(k.trim()) ? "OBC (NCL)" : k.trim();
            boolean seen = false;
            for (String existing : dest) {
                if (existing.equalsIgnoreCase(clean)) {
                    seen = true;
                    break;
                }
            }
            if (!seen) dest.add(clean);
        }
    }

    private void openDetailMode(int mode) {
        if (result == null) return;
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveResultDetailFragment(mode, resolveExamSummary(), test, attemptKey, result, leaderboardStats));
    }

    private boolean isLeaderboardEnabled() {
        if (result != null && !result.leaderboardEnabled) {
            return false;
        }
        EveExamModels.ExamSummary resolved = resolveExamSummary();
        return resolved == null || resolved.enableLeaderboard;
    }

    private boolean canRetake() {
        return exam != null || !TextUtils.isEmpty(attemptKey);
    }

    private void openSubMode(int targetMode) {
        if (result == null) return;
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveTestResultFragment(
                        targetMode,
                        resolveExamSummary(),
                        test,
                        attemptKey,
                        result,
                        leaderboardStats,
                        "",
                        FILTER_ALL,
                        historyList,
                        examTests));
    }

    private static String buildHubOverviewSubtitle(@NonNull EveExamModels.AttemptResult r) {
        return LocaleController.getString(R.string.EveScore) + ": "
                + formatScore(r.score) + " / " + formatScore(r.getScoreDenominator())
                + " \u2022 " + r.getAccuracyPercent() + "% accuracy";
    }

    private static String buildHubReviewSubtitle(@NonNull EveExamModels.AttemptResult r) {
        return r.correct + " right \u2022 " + r.wrong + " wrong \u2022 " + r.unattempted + " skipped";
    }

    private static String buildHubLeaderboardSubtitle(
            @Nullable EveExamModels.LeaderboardStats stats,
            String fallbackRankText) {
        if (stats != null && stats.myRank != null && stats.participants > 0) {
            if (stats.myPercentile != null) {
                return String.format(Locale.US, "Rank #%d / %d \u2022 %.1f%%ile",
                        stats.myRank, stats.participants, stats.myPercentile);
            }
            return "Rank #" + stats.myRank + " / " + stats.participants
                    + " \u2022 Topper: " + formatScore(stats.topperScore);
        }
        if (!TextUtils.isEmpty(fallbackRankText) && fallbackRankText.contains("Loading")) {
            return "Loading rank & percentile...";
        }
        if (stats != null) {
            return stats.participants + " ranked \u2022 View standings";
        }
        return "Rankings & percentile";
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        if (result == null) {
            items.add(UItem.asShadow("Result unavailable."));
            return;
        }

        if (mode == MODE_OVERVIEW) {
            fillOverviewTab(items);
        } else if (mode == MODE_REVIEW) {
            fillReviewTab(items);
        } else if (mode == MODE_LEADERBOARD) {
            fillLeaderboardTab(items);
        } else {
            fillHubItems(items);
        }
        items.add(UItem.asShadow(null));
    }

    private void fillHubItems(ArrayList<UItem> items) {
        // Card 1: Main 3-row navigation card (Overview, Review, Leaderboard)
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_OVERVIEW,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_stats,
                "Overview",
                buildHubOverviewSubtitle(result),
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_REVIEW,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.filled_poll_multiple_24,
                "Review",
                buildHubReviewSubtitle(result),
                null));
        if (isLeaderboardEnabled()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_HUB_LEADERBOARD,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.filled_rating_crown,
                    LocaleController.getString(R.string.EveLeaderboard),
                    buildHubLeaderboardSubtitle(leaderboardStats, rankText),
                    null));
        }

        // Card 2: Standalone View Result PDF card
        items.add(UItem.asShadow(null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_DOWNLOAD_PDF,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_view_file,
                "View Result PDF",
                "Score summary & solutions PDF",
                null));

        // Card 3: Standalone Retake Test card (only when retake is allowed)
        if (canRetake()) {
            items.add(UItem.asShadow(null));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_HUB_RETAKE,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_retry,
                    "Retake Test",
                    "Reset and start a fresh attempt",
                    null));
        }
    }

    private void fillOverviewTab(ArrayList<UItem> items) {
        // 1. Total Score Hero Card
        items.add(ResultCardFactory.of(ID_HERO_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindOverviewHeroCard(root, rp, result);
            }

            @Override
            public String key() {
                return "ov_hero_" + result.score + "_" + result.total + "_" + result.timeTakenSeconds;
            }
        }));
        items.add(UItem.asShadow(null));

        // 2. Statistics Section (4-tile grid + View Details ›)
        items.add(ResultCardFactory.of(ID_STATISTICS_SECTION, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindStatisticsSectionCard(root, rp, result, v -> openDetailMode(EveResultDetailFragment.MODE_STATISTICS));
            }

            @Override
            public String key() {
                return "ov_stats_" + result.correct + "_" + result.wrong + "_" + result.unattempted;
            }
        }));
        items.add(UItem.asShadow(null));

        // 3. Performance Standing Section (2x2 tiles + View Details ›)
        final EveExamModels.LeaderboardStats statsSnapshot = leaderboardStats;
        final EveResultDetailFragment.HistoricalSummary histSnapshot =
                EveResultDetailFragment.computeHistoricalSummary(historyList, result, attemptKey);
        items.add(ResultCardFactory.of(ID_STANDING_SECTION, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindStandingSectionCard(root, rp, result, statsSnapshot, histSnapshot, rankText,
                        v -> openDetailMode(EveResultDetailFragment.MODE_PERFORMANCE));
            }

            @Override
            public String key() {
                String r = statsSnapshot != null && statsSnapshot.myRank != null ? String.valueOf(statsSnapshot.myRank) : rankText;
                return "ov_stand_" + r + "_" + histSnapshot.attemptsCount + "_" + histSnapshot.bestScore;
            }
        }));
        items.add(UItem.asShadow(null));

        // 3b. Answer-Change Insight (shown only when at least 1 answer was changed during attempt)
        final EveExamModels.AnswerChangeSummary changeSummary = EveExamModels.AnswerChangeSummary.compute(
                result.answers,
                EveExamRepository.getInstance().loadFirstAnswerPicks(result.attemptId, attemptKey));
        if (changeSummary.totalChanged() > 0) {
            items.add(ResultCardFactory.of(ID_ANSWER_CHANGES_CARD, new CardBinder() {
                @Override
                public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                    Context ctx = root.getContext();
                    root.setPadding(dp(16), dp(12), dp(16), dp(12));
                    TextView title = new TextView(ctx);
                    title.setText("Answer Changes (" + changeSummary.totalChanged() + ")");
                    title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                    title.setTypeface(AndroidUtilities.bold());
                    title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
                    root.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
                    TextView line = new TextView(ctx);
                    line.setText(changeSummary.formatLine());
                    line.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
                    line.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                    root.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
                @Override
                public String key() {
                    return "ov_changes_" + changeSummary.rightToWrong + "_" + changeSummary.wrongToRight + "_" + changeSummary.wrongToWrong;
                }
            }));
            items.add(UItem.asShadow(null));
        }

        // 4. Cutoff Verdict Card (Interactive Category Picker)
        final CutoffEvaluation cutoffEval = resolveCutoffEvaluationForCategory(selectedCutoffCategory);
        final Double requiredCutoff = resolveRequiredCutoffValue(selectedCutoffCategory);
        final EveExamModels.ExamSummary resolvedExamForCutoff = resolveExamSummary();
        final Double officialPyCutoff = leaderboardStats != null && leaderboardStats.getOfficialCutoffForCategory(selectedCutoffCategory) != null
                ? leaderboardStats.getOfficialCutoffForCategory(selectedCutoffCategory)
                : (resolvedExamForCutoff != null ? resolvedExamForCutoff.getOfficialCutoffForCategory(selectedCutoffCategory) : null);
        final int officialPyYear = leaderboardStats != null && leaderboardStats.officialCutoffYear > 0
                ? leaderboardStats.officialCutoffYear
                : (resolvedExamForCutoff != null ? resolvedExamForCutoff.officialCutoffYear : 0);
        items.add(ResultCardFactory.of(ID_CUTOFF_VERDICT, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindCutoffVerdictCard(root, rp, result, selectedCutoffCategory, requiredCutoff,
                        officialPyCutoff, officialPyYear, cutoffEval,
                        v -> showCategoryCutoffPicker());
            }

            @Override
            public String key() {
                return "ov_cutoff_" + selectedCutoffCategory + "_" + cutoffEval.label + "_" + requiredCutoff + "_" + officialPyCutoff;
            }
        }));
        items.add(UItem.asShadow(null));

        // 5. Analytics & Insights Section (+ View Details ›)
        items.add(ResultCardFactory.of(ID_ANALYTICS_SECTION, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindAnalyticsSummaryCard(root, rp, result, v -> openDetailMode(EveResultDetailFragment.MODE_ANALYTICS));
            }

            @Override
            public String key() {
                return "ov_ana_" + result.correct + "_" + result.wrong + "_" + result.total + "_" + result.timeTakenSeconds;
            }
        }));

        // 5B. Pack 9B: Inline Topic-Wise Accuracy Card (weakest-to-strongest, tap jumps to Review filtered by topic)
        final List<EveResultDetailFragment.TopicBreakdown> topicBreakdowns =
                EveResultDetailFragment.buildTopicBreakdowns(result.answers);
        if (!topicBreakdowns.isEmpty()) {
            final List<EveResultDetailFragment.TopicBreakdown> sortedTopics = new ArrayList<>(topicBreakdowns);
            Collections.sort(sortedTopics, (a, b) -> Integer.compare(a.accuracyPercent, b.accuracyPercent));
            items.add(UItem.asShadow(null));
            items.add(ResultCardFactory.of(ID_TOPIC_ACCURACY_CARD, new CardBinder() {
                @Override
                public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                    bindTopicAccuracyCard(root, rp, sortedTopics, topic -> jumpToReviewWithTopic(topic));
                }

                @Override
                public String key() {
                    return "ov_topics_" + sortedTopics.size() + "_" + result.correct + "_" + result.wrong;
                }
            }));
        }

        // 5C. Pack 9B: Time-Per-Question Insights Card (only when real measured timing data exists)
        final TimeInsights timeInsights = classifyTimeInsights(result.answers, result.timeTakenSeconds);
        if (timeInsights.hasTimingData) {
            items.add(UItem.asShadow(null));
            items.add(ResultCardFactory.of(ID_TIME_INSIGHTS_CARD, new CardBinder() {
                @Override
                public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                    bindTimeInsightsCard(root, rp, timeInsights, filterId -> jumpToReviewWithFilter(filterId));
                }

                @Override
                public String key() {
                    return "ov_time_" + timeInsights.fastWrongCount + "_" + timeInsights.slowCorrectCount + "_" + timeInsights.skippedCount;
                }
            }));
        }

        // 5D. Pack 9B: 1-Tap Re-Attempt Wrong & Skipped Only (Mistake Drill Mode)
        final int wrongAndSkippedCount = result.wrong + result.unattempted;
        if (wrongAndSkippedCount > 0) {
            items.add(UItem.asShadow(null));
            items.add(ResultCardFactory.of(ID_REATTEMPT_WRONG_CARD, new CardBinder() {
                @Override
                public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                    bindReattemptWrongCard(root, rp, wrongAndSkippedCount, loadingReattemptDrill, v -> startWrongAndSkippedDrill());
                }

                @Override
                public String key() {
                    return "ov_reattempt_" + wrongAndSkippedCount + "_" + loadingReattemptDrill;
                }
            }));
        }

        // 6. 1-Tap Weak-Topic Practice Loop
        final WeakTopicPracticeTarget weakTarget = findWeakestPracticeTarget(result, examTests);
        if (weakTarget != null && weakTarget.test != null) {
            items.add(UItem.asShadow(null));
            items.add(ResultCardFactory.of(ID_WEAK_TOPIC_PRACTICE, new CardBinder() {
                @Override
                public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                    bindWeakTopicPracticeCard(root, rp, weakTarget, v -> startWeakTopicPractice(weakTarget));
                }

                @Override
                public String key() {
                    return "ov_weak_" + weakTarget.topicName + "_" + weakTarget.test.id + "_" + weakTarget.accuracyPercent;
                }
            }));
        }
    }

    private void startWeakTopicPractice(@NonNull WeakTopicPracticeTarget target) {
        if (destroyed || target.test == null) return;
        EveExamModels.ExamSummary resolvedExam = resolveExamSummary();
        String aKey = EveExamModels.buildAttemptKey(
                resolvedExam != null ? resolvedExam.id : target.test.examId,
                target.test.id);
        String lang = EveExamRepository.getInstance().resolveInitialLanguageForExam(resolvedExam, aKey);
        EveAdminUiChrome.safePresentFragment(this, new EveTestPlayerFragment(resolvedExam, target.test, "hindi".equals(lang)));
    }

    private static void bindWeakTopicPracticeCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            WeakTopicPracticeTarget target,
            View.OnClickListener onPractice) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(16));
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);

        TextView hdr = new TextView(ctx);
        hdr.setText("Focus Area \u2022 " + target.accuracyPercent + "% accuracy");
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        hdr.setTypeface(AndroidUtilities.bold());
        hdr.setTextColor(orange);
        root.addView(hdr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        TextView titleTv = new TextView(ctx);
        titleTv.setText("Weakest Topic: " + target.topicName);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(black);
        root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        TextView subTv = new TextView(ctx);
        subTv.setText("Recommended set: " + target.test.getDisplayTitle() + " (" + target.test.questionCount + " Qs)");
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        subTv.setTextColor(gray);
        root.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        TextView btn = new TextView(ctx);
        btn.setText("Practice Weak Topic: " + target.topicName);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        btn.setTypeface(AndroidUtilities.bold());
        btn.setGravity(Gravity.CENTER);
        btn.setTextColor(btnText);
        btn.setPadding(dp(14), dp(11), dp(14), dp(11));
        btn.setBackground(Theme.createRoundRectDrawable(dp(10), accent));
        btn.setOnClickListener(onPractice);
        root.addView(btn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void fillReviewTab(ArrayList<UItem> items) {
        final List<EveExamModels.AttemptAnswerReview> answers = result.answers != null ? result.answers : Collections.emptyList();
        if (answers.isEmpty()) {
            items.add(UItem.asShadow("No question review data available for this attempt."));
            return;
        }
        items.add(ResultCardFactory.of(ID_REVIEW_PALETTE, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindQuestionPaletteCard(root, rp, answers, focusedReviewIndex, qIdx -> jumpToReviewQuestion(qIdx));
            }

            @Override
            public String key() {
                return "rev_palette_" + answers.size() + "_" + focusedReviewIndex;
            }
        }));
        items.add(UItem.asShadow(null));

        EveExamModels.ExamSummary resolvedExam = resolveExamSummary();
        if (hasAnyHindiAnswer() || (resolvedExam != null && resolvedExam.isBilingual())) {
            items.add(UItem.asButton(
                    ID_TOGGLE_LANG_ROW,
                    R.drawable.msg_translate,
                    "Solution Language",
                    preferHindi ? "Hindi" : "English"));
        }

        items.add(UItem.asButton(
                ID_TOGGLE_HIDE_ANSWERS_ROW,
                R.drawable.msg_secret,
                "Hide Answers",
                hideAnswersInReview ? "On" : "Off"));

        final int avgSecondsPerQ = (!answers.isEmpty() && result.timeTakenSeconds > 0)
                ? Math.max(1, Math.round(result.timeTakenSeconds / (float) answers.size()))
                : computeAverageQuestionTime(answers);
        final TimeInsights reviewTimeInsights = classifyTimeInsights(answers, result.timeTakenSeconds);

        items.add(ResultCardFactory.of(ID_REVIEW_FILTERS, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindFilterRowCard(root, rp, result, reviewTimeInsights, currentFilter, topicFilter, filterId -> {
                    currentFilter = filterId;
                    if (filterId == FILTER_ALL) {
                        topicFilter = "";
                    }
                    updateList();
                }, () -> {
                    topicFilter = "";
                    updateList();
                });
            }

            @Override
            public String key() {
                return "rev_filter_" + currentFilter + "_" + topicFilter + "_" + reviewTimeInsights.hasTimingData
                        + "_" + reviewTimeInsights.fastWrongCount + "_" + reviewTimeInsights.slowCorrectCount
                        + "_" + result.correct + "_" + result.wrong + "_" + result.unattempted;
            }
        }));

        int addedCount = 0;
        for (int i = 0; i < answers.size(); i++) {
            final int qIndex = i;
            final EveExamModels.AttemptAnswerReview ans = answers.get(i);
            if (ans == null) continue;
            if (!TextUtils.isEmpty(topicFilter) && !topicFilter.equalsIgnoreCase(ans.topic != null ? ans.topic.trim() : "")) {
                continue;
            }
            if (currentFilter == FILTER_CORRECT && !ans.isCorrect()) continue;
            if (currentFilter == FILTER_WRONG && (ans.isUnattempted() || ans.isCorrect())) continue;
            if (currentFilter == FILTER_SKIPPED && !ans.isUnattempted()) continue;
            if (currentFilter == FILTER_FAST_WRONG && !reviewTimeInsights.isFastWrong(ans)) continue;
            if (currentFilter == FILTER_SLOW_CORRECT && !reviewTimeInsights.isSlowCorrect(ans)) continue;
            addedCount++;
            final String expKey = !TextUtils.isEmpty(ans.questionId) ? ans.questionId : ("q_" + i);
            final boolean isHidden = hideAnswersInReview && !revealedInReview.contains(expKey);
            final boolean expExpanded = !isHidden && expandedExplanations.contains(expKey);
            final boolean hi = preferHindi;

            items.add(ResultCardFactory.of(BASE_ANSWER_ID + i, new CardBinder() {
                @Override
                public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                    bindAnswerReviewCard(
                            EveTestResultFragment.this,
                            root,
                            rp,
                            ans,
                            hi,
                            expExpanded,
                            isHidden,
                            avgSecondsPerQ,
                            v -> {
                                focusedReviewIndex = qIndex;
                                if (isHidden) {
                                    revealedInReview.add(expKey);
                                    expandedExplanations.add(expKey);
                                } else if (expandedExplanations.contains(expKey)) {
                                    expandedExplanations.remove(expKey);
                                } else {
                                    expandedExplanations.add(expKey);
                                }
                                updateListPreservingScroll();
                            },
                            a -> toggleBookmark(a),
                            a -> showReportDialog(a)
                    );
                }

                @Override
                public String key() {
                    return "ans_" + expKey + "_" + hi + "_" + expExpanded + "_" + isHidden + "_" + ans.isBookmarked;
                }
            }));
        }
        if (addedCount == 0) {
            items.add(UItem.asShadow("No questions match this filter."));
        }
    }

    private void fillLeaderboardTab(ArrayList<UItem> items) {
        if (!isLeaderboardEnabled()) {
            items.add(UItem.asShadow("Leaderboard is disabled for this exam."));
            return;
        }
        final EveExamModels.LeaderboardStats statsSnapshot = leaderboardStats;
        items.add(ResultCardFactory.of(ID_LB_HERO, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                bindLeaderboardSummaryHero(root, rp, result, statsSnapshot, rankText);
            }

            @Override
            public String key() {
                String r = statsSnapshot != null && statsSnapshot.myRank != null ? String.valueOf(statsSnapshot.myRank) : rankText;
                return "lb_hero_" + r + "_" + result.score;
            }
        }));
    }

    private void jumpToReviewQuestion(int qIdx) {
        if (result == null || result.answers == null || qIdx < 0 || qIdx >= result.answers.size()) {
            return;
        }
        focusedReviewIndex = qIdx;
        EveExamModels.AttemptAnswerReview targetAns = result.answers.get(qIdx);
        boolean hiddenByFilter = false;
        if (targetAns != null) {
            if (currentFilter == FILTER_CORRECT && !targetAns.isCorrect()) {
                hiddenByFilter = true;
            } else if (currentFilter == FILTER_WRONG && (targetAns.isUnattempted() || targetAns.isCorrect())) {
                hiddenByFilter = true;
            } else if (currentFilter == FILTER_SKIPPED && !targetAns.isUnattempted()) {
                hiddenByFilter = true;
            } else if (currentFilter == FILTER_FAST_WRONG || currentFilter == FILTER_SLOW_CORRECT) {
                TimeInsights insights = classifyTimeInsights(result.answers, result.timeTakenSeconds);
                if (currentFilter == FILTER_FAST_WRONG && !insights.isFastWrong(targetAns)) {
                    hiddenByFilter = true;
                } else if (currentFilter == FILTER_SLOW_CORRECT && !insights.isSlowCorrect(targetAns)) {
                    hiddenByFilter = true;
                }
            }
        }
        if (hiddenByFilter) {
            currentFilter = FILTER_ALL;
        }
        if (!TextUtils.isEmpty(topicFilter) && targetAns != null
                && !topicFilter.equalsIgnoreCase(targetAns.topic != null ? targetAns.topic.trim() : "")) {
            topicFilter = "";
        }
        updateList();
        if (listView != null) {
            final int targetItemId = BASE_ANSWER_ID + qIdx;
            listView.post(() -> {
                if (destroyed || listView == null || listView.adapter == null) {
                    return;
                }
                int count = listView.adapter.getItemCount();
                int targetPos = -1;
                for (int p = 0; p < count; p++) {
                    UItem u = listView.adapter.getItem(p);
                    if (u != null && u.id == targetItemId) {
                        targetPos = p;
                        break;
                    }
                }
                if (targetPos >= 0 && listView.getLayoutManager() instanceof LinearLayoutManager) {
                    int barH = simpleActionBar != null && simpleActionBar.getMeasuredHeight() > 0
                            ? simpleActionBar.getMeasuredHeight()
                            : (AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight());
                    int topOffset = barH + dp(8);
                    ((LinearLayoutManager) listView.getLayoutManager()).scrollToPositionWithOffset(targetPos, topOffset);
                }
            });
        }
    }

    private static int computeAverageQuestionTime(List<EveExamModels.AttemptAnswerReview> answers) {
        if (answers == null || answers.isEmpty()) return 0;
        int sum = 0;
        int count = 0;
        for (EveExamModels.AttemptAnswerReview ans : answers) {
            if (ans != null && ans.timeTakenSeconds > 0) {
                sum += ans.timeTakenSeconds;
                count++;
            }
        }
        return count > 0 ? Math.round(sum / (float) count) : 0;
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_HUB_OVERVIEW) {
            openSubMode(MODE_OVERVIEW);
        } else if (item.id == ID_HUB_REVIEW) {
            openSubMode(MODE_REVIEW);
        } else if (item.id == ID_HUB_LEADERBOARD) {
            openSubMode(MODE_LEADERBOARD);
        } else if (item.id == ID_HUB_DOWNLOAD_PDF) {
            exportResultPdf();
        } else if (item.id == ID_HUB_RETAKE) {
            promptReattempt();
        } else if (item.id == ID_TOGGLE_LANG_ROW) {
            toggleResultLanguage();
        } else if (item.id == ID_TOGGLE_HIDE_ANSWERS_ROW) {
            hideAnswersInReview = !hideAnswersInReview;
            revealedInReview.clear();
            updateListPreservingScroll();
        }
    }

    public void toggleBookmark(EveExamModels.AttemptAnswerReview ans) {
        if (ans == null || ans.questionId.isEmpty() || result == null) return;
        EveExamRepository.getInstance().toggleBookmark(attemptKey, result.examName, ans, (bookmarked, err) -> {
            if (destroyed || getParentActivity() == null) return;
            if (!err.isEmpty() || bookmarked == null) {
                BulletinFactory.of(this).createErrorBulletin(!err.isEmpty() ? err : "Could not update bookmark.").show();
                return;
            }
            ans.isBookmarked = bookmarked;
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.info, bookmarked ? "Question bookmarked" : "Bookmark removed").show();
            updateListPreservingScroll();
        });
    }

    public static final String[] REPORT_REASONS = new String[] {
            "Wrong Answer Key",
            "Wrong or Unclear Question",
            "Wrong Translation (EN / HI)",
            "Wrong or Missing Solution",
            "Out of Syllabus",
            "Typo / Formatting Issue",
            "Other"
    };

    public static LinearLayout buildReportReasonGroup(Context context, String[] reasons, int[] pickedIdx, int unusedTextColor) {
        return buildReportReasonGroup(context, reasons, pickedIdx, null);
    }

    public static LinearLayout buildReportReasonGroup(
            Context context,
            String[] reasons,
            int[] pickedIdx,
            @Nullable Theme.ResourcesProvider rp) {
        LinearLayout reasonGroup = new LinearLayout(context);
        reasonGroup.setOrientation(LinearLayout.VERTICAL);
        pickedIdx[0] = 0;
        int uncheckedColor = Theme.getColor(Theme.key_radioBackground, rp);
        int checkedColor = Theme.getColor(Theme.key_radioBackgroundChecked, rp);
        for (int i = 0; i < reasons.length; i++) {
            final int idx = i;
            RadioColorCell cell = new RadioColorCell(context, rp);
            cell.heightDp = 46;
            cell.setCheckColor(uncheckedColor, checkedColor);
            cell.setTextAndValue(reasons[i], i == 0);
            cell.setBackground(Theme.getSelectorDrawable(false, rp));
            cell.setOnClickListener(v -> selectReportReason(reasonGroup, idx, pickedIdx, true));
            reasonGroup.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        return reasonGroup;
    }

    public static void selectReportReason(
            @Nullable LinearLayout reasonGroup,
            int index,
            @NonNull int[] pickedIdx,
            boolean animated) {
        if (reasonGroup == null || index < 0 || index >= reasonGroup.getChildCount()) {
            return;
        }
        pickedIdx[0] = index;
        for (int i = 0; i < reasonGroup.getChildCount(); i++) {
            View child = reasonGroup.getChildAt(i);
            if (child instanceof RadioColorCell) {
                ((RadioColorCell) child).setChecked(i == index, animated);
            }
        }
    }

    public void showReportDialog(EveExamModels.AttemptAnswerReview ans) {
        Activity activity = getParentActivity();
        if (activity == null || ans == null || ans.questionId.isEmpty() || result == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final String[] reasons = REPORT_REASONS;
        final int[] pickedIdx = { 0 };
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(4), 0, 0);

        LinearLayout reasonGroup = buildReportReasonGroup(activity, reasons, pickedIdx, rp);
        box.addView(reasonGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        EditTextBoldCursor commentInput = new EditTextBoldCursor(activity);
        commentInput.setHint("Optional details (up to 500 chars)");
        commentInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        commentInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        commentInput.setCursorColor(Theme.getColor(Theme.key_radioBackgroundChecked, rp));
        box.addView(commentInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 8, 20, 4));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(box);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle(LocaleController.getString(R.string.EveReportQuestion));
        builder.setView(scroll);
        builder.setPositiveButton("Submit Report", (d, w) -> {
            String reason = reasons[pickedIdx[0]];
            String comment = commentInput.getText() != null ? commentInput.getText().toString().trim() : "";
            EveExamRepository.getInstance().submitQuestionReport(
                    ans.questionId,
                    attemptKey,
                    result.examName,
                    ans.questionText,
                    reason,
                    comment,
                    (msg, err) -> {
                        if (destroyed || getParentActivity() == null) return;
                        if (!err.isEmpty()) {
                            BulletinFactory.of(this).createErrorBulletin(err).show();
                        } else {
                            BulletinFactory.of(this).createSuccessBulletin(msg).show();
                        }
                    }
            );
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog reportDialog = builder.create();
        reportDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(commentInput));
        showDialog(reportDialog);
    }

    public void promptReattempt() {
        Activity activity = getParentActivity();
        if (activity == null || attemptKey.isEmpty()) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.EveReattemptConfirmTitle));
        builder.setMessage(LocaleController.getString(R.string.EveReattemptConfirmBody));
        builder.setPositiveButton(LocaleController.getString(R.string.EveReattempt), (d, w) ->
                EveExamRepository.getInstance().resetForReattempt(attemptKey, (ok, err) -> {
                    if (destroyed || getParentActivity() == null) return;
                    if (!err.isEmpty()) {
                        BulletinFactory.of(this).createErrorBulletin(err).show();
                        return;
                    }
                    EveAdminUiChrome.safePresentFragment(
                            EveTestResultFragment.this, new EveTestPlayerFragment(exam, test), true);
                }));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void openLeaderboard() {
        String key = attemptKey.isEmpty() ? "overall" : attemptKey;
        String title = result != null && !result.examName.isEmpty() ? result.examName : LocaleController.getString(R.string.EveLeaderboard);
        EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment(key, title));
    }

    private static String formatScore(double score) {
        return EveResultDetailFragment.formatScore(score);
    }

    private static String formatDuration(int seconds) {
        return EveResultDetailFragment.formatDuration(seconds);
    }

    // ---- Card Builders (Telegram-native Java 8 Views, zero custom View subclasses) ----

    private static void bindOverviewHeroCard(LinearLayout root, Theme.ResourcesProvider rp, EveExamModels.AttemptResult r) {
        Context ctx = root.getContext();
        root.setPadding(dp(18), dp(18), dp(18), dp(16));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        TextView eyebrow = new TextView(ctx);
        eyebrow.setText("TOTAL SCORE");
        eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        eyebrow.setTypeface(AndroidUtilities.bold());
        eyebrow.setTextColor(gray);
        root.addView(eyebrow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView scoreTv = new TextView(ctx);
        scoreTv.setText(formatScore(r.score) + " / " + formatScore(r.getScoreDenominator()));
        scoreTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 28);
        scoreTv.setTypeface(AndroidUtilities.bold());
        scoreTv.setTextColor(black);
        row.addView(scoreTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView pctBadge = new TextView(ctx);
        pctBadge.setText(EveResultDetailFragment.computeScorePercent(r) + "% Score");
        pctBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        pctBadge.setTypeface(AndroidUtilities.bold());
        pctBadge.setTextColor(accent);
        pctBadge.setPadding(dp(12), dp(6), dp(12), dp(6));
        pctBadge.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.14f)));
        row.addView(pctBadge);

        TextView meta = new TextView(ctx);
        meta.setText(LocaleController.getString(R.string.EveTimeTaken) + ": " + formatDuration(r.timeTakenSeconds)
                + (r.counted == 0 ? "  \u2022  Extra Attempt" : ""));
        meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        meta.setTextColor(gray);
        root.addView(meta);

        if (r.disqualifiedBlankRule) {
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            TextView dqWarn = new TextView(ctx);
            dqWarn.setText(String.format(Locale.US,
                    "\u26A0 OMR Disqualification Rule Triggered: %d blank question(s) exceeded %.0f%% unmarked limit (Blank penalty: -%s).",
                    r.unmarkedCount, r.disqualifyBlankPct, formatScore(r.blankPenaltyTotal)));
            dqWarn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            dqWarn.setTypeface(AndroidUtilities.bold());
            dqWarn.setTextColor(red);
            dqWarn.setPadding(dp(12), dp(8), dp(12), dp(8));
            dqWarn.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(red, 0.12f)));
            root.addView(dqWarn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        } else if (r.omrFifthOptionEnabled && (r.blankPenaltyTotal > 0.001 || r.explicitECount > 0)) {
            int orange = Theme.getColor(Theme.key_color_orange, rp);
            TextView omrLine = new TextView(ctx);
            omrLine.setText("Option E (Not Attempted): " + r.explicitECount
                    + "  \u2022  Blank Unmarked: " + r.unmarkedCount
                    + (r.blankPenaltyTotal > 0.001 ? (" (-" + formatScore(r.blankPenaltyTotal) + " penalty)") : ""));
            omrLine.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            omrLine.setTextColor(r.blankPenaltyTotal > 0.001 ? orange : gray);
            root.addView(omrLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }
    }

    private static void bindStatisticsSectionCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            View.OnClickListener onDetails) {
        Context ctx = root.getContext();
        root.setPadding(dp(12), dp(14), dp(12), dp(16));
        addSectionHeaderRow(root, rp, "Statistics", onDetails);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));

        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        addMetricTile(row, String.valueOf(r.correct), "Right", green, 2);
        addMetricTile(row, String.valueOf(r.wrong), "Wrong", red, 2);
        addMetricTile(row, String.valueOf(r.unattempted), "Skipped", gray, 2);
        addMetricTile(row, r.getAccuracyPercent() + "%", "Accuracy", accent, 2);

        if (r.blankPenaltyTotal > 0.001 || r.explicitECount > 0) {
            TextView extra = new TextView(ctx);
            extra.setText("Option E: " + r.explicitECount
                    + "  \u2022  Unmarked: " + r.unmarkedCount
                    + "  \u2022  Blank Penalty: -" + formatScore(r.blankPenaltyTotal));
            extra.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            extra.setTextColor(r.blankPenaltyTotal > 0.001 ? red : gray);
            root.addView(extra, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }
    }

    private static void bindStandingSectionCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            @Nullable EveExamModels.LeaderboardStats stats,
            EveResultDetailFragment.HistoricalSummary hist,
            String fallbackRankText,
            View.OnClickListener onDetails) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(16));
        addSectionHeaderRow(root, rp, "Performance Standing", onDetails);

        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int purple = Theme.getColor(Theme.key_color_purple, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);

        String rankVal;
        if (stats != null && stats.myRank != null && stats.participants > 0) {
            rankVal = "#" + stats.myRank + " / " + stats.participants;
        } else if (!TextUtils.isEmpty(fallbackRankText) && fallbackRankText.contains("Loading")) {
            rankVal = "Loading...";
        } else if (stats != null) {
            rankVal = "Unranked";
        } else {
            rankVal = "Unavailable";
        }

        String pctVal;
        if (r.percentileReady && r.percentile != null && r.peerCount >= 10) {
            double topPct = Math.max(0.1, Math.round((100.0 - r.percentile) * 10.0) / 10.0);
            pctVal = String.format(Locale.US, "Top %.1f%% \u2022 %.1f%%ile (%d students)",
                    topPct, r.percentile, r.peerCount);
        } else if (stats != null && stats.myPercentile != null && stats.participants >= 10) {
            double topPct = Math.max(0.1, Math.round((100.0 - stats.myPercentile) * 10.0) / 10.0);
            pctVal = String.format(Locale.US, "Top %.1f%% \u2022 %.1f%%ile (%d students)",
                    topPct, stats.myPercentile, stats.participants);
        } else {
            pctVal = "Early attempt \u2022 Percentile unlocks at 10+ students";
        }

        String batchVal = (stats != null && stats.participants > 0)
                ? ("Top: " + formatScore(stats.topperScore) + " \u2022 Avg: " + formatScore(stats.averageScore))
                : "Syncing batch...";

        String histVal = hist.hasMultipleAttempts
                ? ("Best: " + formatScore(hist.bestScore) + " \u2022 Avg: " + formatScore(hist.averageScore))
                : ("Best: " + formatScore(hist.bestScore) + " (1st attempt)");

        LinearLayout row1 = new LinearLayout(ctx);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setBaselineAligned(false);
        root.addView(row1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 8));
        addStandingTile(row1, "Overall Rank", rankVal, accent, black, gray, grayBg);
        addStandingTile(row1, "Percentile Score", pctVal, purple, black, gray, grayBg);

        LinearLayout row2 = new LinearLayout(ctx);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setBaselineAligned(false);
        root.addView(row2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        addStandingTile(row2, "Batch Performance", batchVal, green, black, gray, grayBg);
        addStandingTile(row2, "Historical Best & Avg", histVal, accent, black, gray, grayBg);
    }

    private static void bindCutoffVerdictCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            String selectedCategory,
            @Nullable Double requiredCutoff,
            @Nullable Double officialPyCutoff,
            int officialPyYear,
            CutoffEvaluation eval,
            View.OnClickListener onPickCategory) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(16));

        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int blueText = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        TextView titleTv = new TextView(ctx);
        titleTv.setText(eval.estimated ? "Cutoff Verdict (Estimated)" : "Cutoff Verdict");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(black);
        topRow.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView catBtn = new TextView(ctx);
        catBtn.setText(selectedCategory + " \u25BE");
        catBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        catBtn.setTypeface(AndroidUtilities.bold());
        catBtn.setTextColor(blueText);
        catBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        catBtn.setBackground(EveResultDetailFragment.createRoundedBorderSelectorDrawable(
                dp(8), Theme.multAlpha(blueText, 0.10f), Theme.multAlpha(blueText, 0.35f), Math.max(1, dp(1f)), selector));
        catBtn.setOnClickListener(onPickCategory);
        topRow.addView(catBtn);

        String badgeLabel;
        int badgeColor;
        if (eval.insufficientData) {
            badgeLabel = "Insufficient Data";
            badgeColor = orange;
        } else if (eval.calibrating || !eval.hasCutoff) {
            badgeLabel = "Calibrating";
            badgeColor = blueText;
        } else if (eval.cleared) {
            badgeLabel = eval.estimated ? "Est. Qualified" : "Qualified";
            badgeColor = green;
        } else {
            badgeLabel = eval.estimated ? "Est. Below" : "Not Qualified";
            badgeColor = red;
        }

        LinearLayout midRow = new LinearLayout(ctx);
        midRow.setOrientation(LinearLayout.HORIZONTAL);
        midRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(midRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView statusBadge = new TextView(ctx);
        statusBadge.setText(badgeLabel);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        statusBadge.setTypeface(AndroidUtilities.bold());
        statusBadge.setTextColor(badgeColor);
        statusBadge.setPadding(dp(10), dp(5), dp(10), dp(5));
        statusBadge.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(badgeColor, 0.14f)));
        midRow.addView(statusBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 10, 0));

        TextView explainTv = new TextView(ctx);
        explainTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        explainTv.setTextColor(black);
        if (!TextUtils.isEmpty(eval.label)) {
            explainTv.setText(eval.label);
        } else {
            explainTv.setText("Smart Auto cutoff needs enough student attempts for " + selectedCategory + ".");
            explainTv.setTextColor(gray);
        }
        midRow.addView(explainTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        View sep = new View(ctx);
        sep.setBackgroundColor(divider);
        root.addView(sep, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 4, 0, 8));

        LinearLayout compareRow = new LinearLayout(ctx);
        compareRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(compareRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView reqTv = new TextView(ctx);
        String reqPrefix = eval.estimated ? ("Estimated (" + selectedCategory + "): ") : ("Target (" + selectedCategory + "): ");
        reqTv.setText(reqPrefix + (requiredCutoff != null ? formatScore(requiredCutoff) : "Insufficient data"));
        reqTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        reqTv.setTextColor(requiredCutoff != null ? orange : gray);
        reqTv.setTypeface(AndroidUtilities.bold());
        compareRow.addView(reqTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView yoursTv = new TextView(ctx);
        yoursTv.setText("Your Score: " + formatScore(r.score));
        yoursTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        yoursTv.setTypeface(AndroidUtilities.bold());
        yoursTv.setTextColor(black);
        compareRow.addView(yoursTv);

        if (officialPyCutoff != null) {
            TextView offTv = new TextView(ctx);
            offTv.setText("Official Previous-Year"
                    + (officialPyYear > 0 ? (" (" + officialPyYear + ")") : "")
                    + ": " + formatScore(officialPyCutoff));
            offTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            offTv.setTextColor(blueText);
            root.addView(offTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }
    }

    private static void bindAnalyticsSummaryCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            View.OnClickListener onDetails) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(16));
        addSectionHeaderRow(root, rp, "Analytics & Insights", onDetails);

        int totalQs = Math.max(1, r.total > 0 ? r.total : (r.correct + r.wrong + r.unattempted));
        int attemptedPct = Math.min(100, Math.round(((r.correct + r.wrong) * 100f) / totalQs));
        int accuracyPct = r.getAccuracyPercent();
        int avgPerQ = r.timeTakenSeconds > 0 ? Math.round(r.timeTakenSeconds / (float) totalQs) : 0;

        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

        int accColor = accuracyPct >= 75 ? green : (accuracyPct >= 45 ? orange : red);
        String accTier = accuracyPct >= 75 ? "Strong Accuracy" : (accuracyPct >= 45 ? "Moderate Accuracy" : "Needs Focus");

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 8));

        addMetricTile(row, attemptedPct + "%", "Attempted", accent, 3);
        addMetricTile(row, accuracyPct + "%", "Accuracy", accColor, 3);
        addMetricTile(row, avgPerQ > 0 ? (avgPerQ + "s") : "\u2014", "Avg / Q", gray, 3);

        TextView tierTv = new TextView(ctx);
        tierTv.setText("\u2022  " + accTier + "  \u2022  Tap View Details for topic breakdown & slowest questions");
        tierTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tierTv.setTextColor(gray);
        root.addView(tierTv);
    }

    private static void bindQuestionPaletteCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            List<EveExamModels.AttemptAnswerReview> answers,
            int focusedIdx,
            IntConsumer onSelectQuestion) {
        Context ctx = root.getContext();
        root.setPadding(dp(14), dp(12), dp(14), dp(12));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);

        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView title = new TextView(ctx);
        title.setText("Question Palette");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(black);
        topRow.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        addLegendDot(topRow, "Right", green, gray);
        addLegendDot(topRow, "Wrong", red, gray);
        addLegendDot(topRow, "Skipped", Theme.multAlpha(gray, 0.55f), gray);

        RecyclerListView paletteList = new RecyclerListView(ctx);
        paletteList.setLayoutManager(new LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false));
        paletteList.setClipToPadding(false);
        paletteList.setOverScrollMode(View.OVER_SCROLL_NEVER);
        paletteList.setAdapter(new PaletteAdapter(answers, focusedIdx, rp, onSelectQuestion));
        root.addView(paletteList, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));
        if (focusedIdx >= 0 && focusedIdx < answers.size()) {
            paletteList.scrollToPosition(focusedIdx);
        }
    }

    private static void addLegendDot(LinearLayout row, String label, int dotColor, int textColor) {
        Context ctx = row.getContext();
        View dot = new View(ctx);
        dot.setBackground(Theme.createRoundRectDrawable(dp(4), dotColor));
        row.addView(dot, LayoutHelper.createLinear(8, 8, Gravity.CENTER_VERTICAL, 8, 0, 4, 0));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        tv.setTextColor(textColor);
        row.addView(tv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
    }

    public static final class TimeInsights {
        public final boolean hasTimingData;
        public final double avgSeconds;
        public final double fastWrongThreshold;
        public final double slowCorrectThreshold;
        public final int fastWrongCount;
        public final int slowCorrectCount;
        public final int skippedCount;

        public TimeInsights(
                boolean hasTimingData,
                double avgSeconds,
                double fastWrongThreshold,
                double slowCorrectThreshold,
                int fastWrongCount,
                int slowCorrectCount,
                int skippedCount) {
            this.hasTimingData = hasTimingData;
            this.avgSeconds = avgSeconds;
            this.fastWrongThreshold = fastWrongThreshold;
            this.slowCorrectThreshold = slowCorrectThreshold;
            this.fastWrongCount = fastWrongCount;
            this.slowCorrectCount = slowCorrectCount;
            this.skippedCount = skippedCount;
        }

        public boolean isFastWrong(@Nullable EveExamModels.AttemptAnswerReview ans) {
            return hasTimingData && ans != null && !ans.isUnattempted() && !ans.isCorrect()
                    && ans.timeTakenSeconds > 0 && ans.timeTakenSeconds < fastWrongThreshold;
        }

        public boolean isSlowCorrect(@Nullable EveExamModels.AttemptAnswerReview ans) {
            return hasTimingData && ans != null && ans.isCorrect()
                    && ans.timeTakenSeconds > slowCorrectThreshold;
        }
    }

    public static TimeInsights classifyTimeInsights(
            @Nullable List<EveExamModels.AttemptAnswerReview> answers,
            int totalTimeSeconds) {
        if (answers == null || answers.isEmpty()) {
            return new TimeInsights(false, 0, 15, 60, 0, 0, 0);
        }
        int timedCount = 0;
        long timedSum = 0;
        int skipped = 0;
        for (EveExamModels.AttemptAnswerReview a : answers) {
            if (a == null) continue;
            if (a.isUnattempted()) skipped++;
            if (a.timeTakenSeconds > 0) {
                timedCount++;
                timedSum += a.timeTakenSeconds;
            }
        }
        if (timedCount == 0) {
            return new TimeInsights(false, 0, 15, 60, 0, 0, skipped);
        }
        double avg = timedSum / (double) timedCount;
        if (avg <= 0 && totalTimeSeconds > 0) {
            avg = totalTimeSeconds / (double) Math.max(1, answers.size());
        }
        double fastThresh = Math.min(15.0, 0.5 * avg);
        double slowThresh = Math.max(60.0, 1.8 * avg);
        int fastWrong = 0;
        int slowCorrect = 0;
        for (EveExamModels.AttemptAnswerReview a : answers) {
            if (a == null) continue;
            if (!a.isUnattempted() && !a.isCorrect() && a.timeTakenSeconds > 0 && a.timeTakenSeconds < fastThresh) {
                fastWrong++;
            } else if (a.isCorrect() && a.timeTakenSeconds > slowThresh) {
                slowCorrect++;
            }
        }
        return new TimeInsights(true, avg, fastThresh, slowThresh, fastWrong, slowCorrect, skipped);
    }

    private void jumpToReviewWithFilter(int filterId) {
        if (result == null) return;
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveTestResultFragment(
                        MODE_REVIEW,
                        resolveExamSummary(),
                        test,
                        attemptKey,
                        result,
                        leaderboardStats,
                        "",
                        filterId,
                        historyList,
                        examTests));
    }

    private void jumpToReviewWithTopic(@NonNull String topic) {
        if (result == null) return;
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveTestResultFragment(
                        MODE_REVIEW,
                        resolveExamSummary(),
                        test,
                        attemptKey,
                        result,
                        leaderboardStats,
                        topic.trim(),
                        FILTER_ALL,
                        historyList,
                        examTests));
    }

    private void startWrongAndSkippedDrill() {
        if (destroyed || loadingReattemptDrill || result == null || result.answers == null) return;
        final Set<String> targetIds = new HashSet<>();
        for (EveExamModels.AttemptAnswerReview a : result.answers) {
            if (a != null && !a.isCorrect() && !TextUtils.isEmpty(a.questionId)) {
                targetIds.add(a.questionId.trim());
            }
        }
        if (targetIds.isEmpty()) {
            return;
        }
        loadingReattemptDrill = true;
        updateList();
        String baseExamId = result.examId != null ? result.examId : "";
        int sep = baseExamId.indexOf("__");
        if (sep > 0) baseExamId = baseExamId.substring(0, sep);
        final String resolvedBaseExamId = baseExamId;
        EveExamRepository.getInstance().loadMistakeNotebook(resolvedBaseExamId, null, true, (data, err) -> {
            if (destroyed || isFragmentFinishing()) return;
            loadingReattemptDrill = false;
            updateList();
            List<EveExamModels.MistakeDrillItem> drillList = new ArrayList<>();
            if (data != null && data.items != null) {
                int num = 1;
                for (EveExamModels.MistakeItem m : data.items) {
                    if (m != null && targetIds.contains(m.questionId) && m.hasOptions()) {
                        drillList.add(m.toDrillItem(num++));
                        if (drillList.size() >= 25) break;
                    }
                }
            }
            if (drillList.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin(
                        !TextUtils.isEmpty(err) ? err : "Could not load question options for drill. Try Mistake Notebook in Study Hub."
                ).show();
                return;
            }
            String title = !TextUtils.isEmpty(result.examName) ? result.examName : "Wrong & Skipped";
            EveAdminUiChrome.safePresentFragment(this, EveTestPlayerFragment.forMistakeDrill(drillList, title, preferHindi));
        });
    }

    private interface StringConsumer {
        void accept(String value);
    }

    private static void bindTopicAccuracyCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            List<EveResultDetailFragment.TopicBreakdown> topics,
            StringConsumer onTopicClick) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);

        TextView hdr = new TextView(ctx);
        hdr.setText("Topic-Wise Accuracy");
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        hdr.setTypeface(AndroidUtilities.bold());
        hdr.setTextColor(black);
        root.addView(hdr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));

        TextView sub = new TextView(ctx);
        sub.setText("Weakest to strongest \u2022 Tap a topic to review questions");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        sub.setTextColor(gray);
        root.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        int maxRows = Math.min(8, topics.size());
        for (int i = 0; i < maxRows; i++) {
            final EveResultDetailFragment.TopicBreakdown tb = topics.get(i);
            int barColor = tb.accuracyPercent >= 70 ? green : (tb.accuracyPercent >= 40 ? orange : red);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(10), dp(8), dp(10), dp(8));
            row.setBackground(Theme.createRoundRectDrawable(dp(10), grayBg));
            row.setOnClickListener(v -> onTopicClick.accept(tb.topic));

            LinearLayout top = new LinearLayout(ctx);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(ctx);
            name.setText(tb.topic);
            name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            name.setTypeface(AndroidUtilities.bold());
            name.setTextColor(black);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(name, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView stat = new TextView(ctx);
            stat.setText(tb.correctCount + "/" + tb.totalCount + " (" + tb.accuracyPercent + "%)");
            stat.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            stat.setTypeface(AndroidUtilities.bold());
            stat.setTextColor(barColor);
            top.addView(stat, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            row.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            LinearLayout track = new LinearLayout(ctx);
            track.setOrientation(LinearLayout.HORIZONTAL);
            track.setBackground(Theme.createRoundRectDrawable(dp(3), Theme.multAlpha(barColor, 0.18f)));
            int pct = Math.max(0, Math.min(100, tb.accuracyPercent));
            if (pct > 0) {
                View fill = new View(ctx);
                fill.setBackground(Theme.createRoundRectDrawable(dp(3), barColor));
                track.addView(fill, new LinearLayout.LayoutParams(0, dp(6), pct));
            }
            if (pct < 100) {
                View rest = new View(ctx);
                track.addView(rest, new LinearLayout.LayoutParams(0, dp(6), 100 - pct));
            }
            row.addView(track, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 6));
            root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, i == maxRows - 1 ? 0 : 8));
        }
    }

    private static void bindTimeInsightsCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            TimeInsights ti,
            IntConsumer onFilterTap) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);

        TextView hdr = new TextView(ctx);
        hdr.setText("Time-Per-Question Insights");
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        hdr.setTypeface(AndroidUtilities.bold());
        hdr.setTextColor(black);
        root.addView(hdr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));

        TextView sub = new TextView(ctx);
        sub.setText(String.format(Locale.US, "Avg %.0fs/Q \u2022 Tap a tile to review those questions", ti.avgSeconds));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        sub.setTextColor(gray);
        root.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        addInsightTile(row, "Fast-Wrong", ti.fastWrongCount + " Silly", red, grayBg, black, gray, v -> onFilterTap.accept(FILTER_FAST_WRONG));
        addInsightTile(row, "Slow-Correct", ti.slowCorrectCount + " Traps", orange, grayBg, black, gray, v -> onFilterTap.accept(FILTER_SLOW_CORRECT));
        addInsightTile(row, "Skipped", String.valueOf(ti.skippedCount), gray, grayBg, black, gray, v -> onFilterTap.accept(FILTER_SKIPPED));
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private static void addInsightTile(
            LinearLayout row,
            String title,
            String value,
            int accentColor,
            int bgColor,
            int black,
            int gray,
            View.OnClickListener onClick) {
        Context ctx = row.getContext();
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(dp(8), dp(10), dp(8), dp(10));
        tile.setBackground(Theme.createRoundRectDrawable(dp(10), bgColor));
        tile.setOnClickListener(onClick);
        TextView valTv = new TextView(ctx);
        valTv.setText(value);
        valTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        valTv.setTypeface(AndroidUtilities.bold());
        valTv.setTextColor(accentColor);
        valTv.setGravity(Gravity.CENTER);
        tile.addView(valTv);
        TextView lblTv = new TextView(ctx);
        lblTv.setText(title);
        lblTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
        lblTv.setTextColor(gray);
        lblTv.setGravity(Gravity.CENTER);
        tile.addView(lblTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        row.addView(tile, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 3, 0, 3, 0));
    }

    private static void bindReattemptWrongCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            int count,
            boolean loading,
            View.OnClickListener onClick) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

        TextView title = new TextView(ctx);
        title.setText("Fix Your Mistakes Now");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(black);
        root.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));

        TextView sub = new TextView(ctx);
        sub.setText(count + " wrong & skipped question(s) ready for a quick drill.");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        sub.setTextColor(gray);
        root.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        TextView btn = new TextView(ctx);
        btn.setText(loading ? "Loading drill..." : "Re-Attempt Wrong & Skipped Only");
        btn.setGravity(Gravity.CENTER);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        btn.setTypeface(AndroidUtilities.bold());
        btn.setTextColor(btnText);
        btn.setPadding(dp(16), dp(11), dp(16), dp(11));
        btn.setBackground(Theme.createRoundRectDrawable(dp(10), accent));
        btn.setEnabled(!loading);
        btn.setOnClickListener(onClick);
        root.addView(btn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private static void bindFilterRowCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            TimeInsights ti,
            int activeFilter,
            String activeTopic,
            IntConsumer onSelect,
            Runnable onClearTopic) {
        Context ctx = root.getContext();
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(8), dp(12), dp(8));

        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int normalBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int normalText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int totalCount = r.answers != null ? r.answers.size() : r.total;

        HorizontalScrollView scroll = new HorizontalScrollView(ctx);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        scroll.addView(row);

        List<int[]> ids = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        ids.add(new int[] { FILTER_ALL });
        labels.add("All (" + totalCount + ")");
        ids.add(new int[] { FILTER_CORRECT });
        labels.add("Right (" + r.correct + ")");
        ids.add(new int[] { FILTER_WRONG });
        labels.add("Wrong (" + r.wrong + ")");
        ids.add(new int[] { FILTER_SKIPPED });
        labels.add("Skipped (" + r.unattempted + ")");
        if (ti != null && ti.hasTimingData) {
            ids.add(new int[] { FILTER_FAST_WRONG });
            labels.add("Fast-Wrong (" + ti.fastWrongCount + ")");
            ids.add(new int[] { FILTER_SLOW_CORRECT });
            labels.add("Slow-Correct (" + ti.slowCorrectCount + ")");
        }

        for (int i = 0; i < ids.size(); i++) {
            final int filterId = ids.get(i)[0];
            boolean active = activeFilter == filterId;
            TextView chip = new TextView(ctx);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setText(labels.get(i));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setPadding(dp(12), dp(8), dp(12), dp(8));
            chip.setBackground(Theme.createRoundRectDrawable(dp(8), active ? accent : normalBg));
            chip.setTextColor(active ? btnText : normalText);
            chip.setOnClickListener(v -> onSelect.accept(filterId));
            row.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, i == ids.size() - 1 ? 0 : 6, 0));
        }
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(activeTopic)) {
            TextView topicChip = new TextView(ctx);
            topicChip.setText("Topic: " + activeTopic + "  \u00D7");
            topicChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            topicChip.setTypeface(AndroidUtilities.bold());
            topicChip.setTextColor(accent);
            topicChip.setPadding(dp(10), dp(5), dp(10), dp(5));
            topicChip.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(accent, 0.14f)));
            topicChip.setOnClickListener(v -> onClearTopic.run());
            root.addView(topicChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }
    }

    private static void bindAnswerReviewCard(
            @Nullable BaseFragment hostFragment,
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptAnswerReview ans,
            boolean hi,
            boolean expanded,
            boolean hideAnswer,
            int avgSecondsPerQ,
            View.OnClickListener onToggleExp,
            ReviewCallback onBookmark,
            ReviewCallback onReport) {
        Context ctx = root.getContext();
        root.setPadding(dp(16), dp(14), dp(16), dp(14));

        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int blueText = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);

        String statusIcon;
        String statusLabel;
        int statusColor;
        if (hideAnswer) {
            statusIcon = "?";
            statusLabel = "Hidden";
            statusColor = gray;
        } else if (ans.isUnattempted()) {
            statusIcon = "\u2013";
            statusLabel = LocaleController.getString(R.string.EveUnattempted);
            statusColor = gray;
        } else if (ans.isCorrect()) {
            statusIcon = "\u2713";
            statusLabel = "Right";
            statusColor = green;
        } else {
            statusIcon = "\u2717";
            statusLabel = "Wrong";
            statusColor = red;
        }

        // Top Header: Status Icon + Question N + Status Pill + Bookmark + Report icons
        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView iconTv = new TextView(ctx);
        iconTv.setText(statusIcon);
        iconTv.setGravity(Gravity.CENTER);
        iconTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        iconTv.setTypeface(AndroidUtilities.bold());
        iconTv.setTextColor(statusColor);
        iconTv.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(statusColor, 0.14f)));
        headerRow.addView(iconTv, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        TextView qHeader = new TextView(ctx);
        String timeMeta = ans.timeTakenSeconds > 0 ? (" \u2022 " + ans.timeTakenSeconds + "s") : "";
        String topicMeta = !ans.topic.trim().isEmpty() ? (" \u2022 " + ans.topic.trim()) : "";
        qHeader.setText("Question " + ans.number + topicMeta + timeMeta);
        qHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        qHeader.setTypeface(AndroidUtilities.bold());
        qHeader.setTextColor(gray);
        headerRow.addView(qHeader, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

        TextView statusPill = new TextView(ctx);
        statusPill.setText(statusLabel);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        statusPill.setTypeface(AndroidUtilities.bold());
        statusPill.setTextColor(statusColor);
        statusPill.setPadding(dp(8), dp(3), dp(8), dp(3));
        statusPill.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(statusColor, 0.14f)));
        headerRow.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 4, 0));

        ImageView bookmarkIcon = new ImageView(ctx);
        bookmarkIcon.setScaleType(ImageView.ScaleType.CENTER);
        bookmarkIcon.setImageResource(ans.isBookmarked ? R.drawable.msg_saved : R.drawable.outline_saved_24);
        bookmarkIcon.setColorFilter(new PorterDuffColorFilter(ans.isBookmarked ? accent : gray, PorterDuff.Mode.MULTIPLY));
        bookmarkIcon.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
        bookmarkIcon.setContentDescription(LocaleController.getString(ans.isBookmarked ? R.string.EveBookmarked : R.string.EveBookmark));
        bookmarkIcon.setOnClickListener(v -> onBookmark.accept(ans));
        headerRow.addView(bookmarkIcon, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL));

        ImageView reportIcon = new ImageView(ctx);
        reportIcon.setScaleType(ImageView.ScaleType.CENTER);
        reportIcon.setImageResource(R.drawable.msg_report);
        reportIcon.setColorFilter(new PorterDuffColorFilter(gray, PorterDuff.Mode.MULTIPLY));
        reportIcon.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
        reportIcon.setContentDescription(LocaleController.getString(R.string.EveReportQuestion));
        reportIcon.setOnClickListener(v -> onReport.accept(ans));
        headerRow.addView(reportIcon, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL));

        // Question Text
        TextView qText = EveAnimatedEmojiHelper.createEmojiTextView(ctx);
        qText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        qText.setLineSpacing(dp(3), 1f);
        qText.setTextColor(black);
        EveAnimatedEmojiHelper.bindText(qText, ans.getLocalizedQuestion(hi));
        root.addView(qText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        if (!ans.imageUrl.isEmpty()) {
            ImageView qImg = new ImageView(ctx);
            qImg.setAdjustViewBounds(true);
            qImg.setMaxHeight(dp(240));
            qImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qImg.setContentDescription("Question diagram (tap to zoom)");
            EveTestPlayerFragment.bindDiagramImage(hostFragment, qImg, ans.imageUrl);
            root.addView(qImg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        // 4-Option (A / B / C / D) Rows
        for (int i = 0; i < OPTION_LETTERS.length; i++) {
            String letter = OPTION_LETTERS[i];
            boolean isCorrectOpt = !hideAnswer && letter.equalsIgnoreCase(ans.correct);
            boolean isWrongSelected = !hideAnswer && !ans.isUnattempted() && !ans.isCorrect() && letter.equalsIgnoreCase(ans.selected);

            String optionBody = "";
            if (isCorrectOpt) {
                optionBody = ans.getLocalizedCorrectText(hi);
            } else if (isWrongSelected) {
                optionBody = ans.getLocalizedSelectedText(hi);
            }

            int fill;
            int stroke;
            int textCol;
            String tagText;
            if (isCorrectOpt) {
                fill = Theme.multAlpha(green, 0.12f);
                stroke = Theme.multAlpha(green, 0.45f);
                textCol = green;
                tagText = ans.isCorrect() ? "\u2713 Your Pick \u2022 Correct" : "\u2713 Correct";
            } else if (isWrongSelected) {
                fill = Theme.multAlpha(red, 0.12f);
                stroke = Theme.multAlpha(red, 0.45f);
                textCol = red;
                tagText = "\u2717 Your Pick";
            } else {
                fill = grayBg;
                stroke = Theme.multAlpha(divider, 0.65f);
                textCol = gray;
                tagText = "";
            }

            LinearLayout optRow = new LinearLayout(ctx);
            optRow.setOrientation(LinearLayout.HORIZONTAL);
            optRow.setGravity(Gravity.CENTER_VERTICAL);
            optRow.setPadding(dp(10), dp(8), dp(10), dp(8));
            optRow.setBackground(EveResultDetailFragment.createRoundedBorderDrawable(
                    dp(10), fill, stroke, Math.max(1, dp(1f))));

            TextView badge = new TextView(ctx);
            badge.setText(letter);
            badge.setGravity(Gravity.CENTER);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            badge.setTypeface(AndroidUtilities.bold());
            badge.setTextColor((isCorrectOpt || isWrongSelected) ? btnText : black);
            badge.setBackground(Theme.createRoundRectDrawable(dp(11),
                    isCorrectOpt ? green : (isWrongSelected ? red : Theme.multAlpha(gray, 0.25f))));
            optRow.addView(badge, LayoutHelper.createLinear(22, 22, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            TextView optTv = EveAnimatedEmojiHelper.createEmojiTextView(ctx);
            optTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            optTv.setTextColor((isCorrectOpt || isWrongSelected) ? textCol : gray);
            String displayText = !TextUtils.isEmpty(optionBody) ? optionBody : ("Option " + letter);
            EveAnimatedEmojiHelper.bindText(optTv, displayText);
            optRow.addView(optTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

            if (!tagText.isEmpty()) {
                TextView tagTv = new TextView(ctx);
                tagTv.setText(tagText);
                tagTv.setSingleLine(true);
                tagTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                tagTv.setTypeface(AndroidUtilities.bold());
                tagTv.setTextColor(textCol);
                optRow.addView(tagTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            }
            root.addView(optRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
        }

        // Expandable View Solution Toggle
        TextView expToggleBtn = new TextView(ctx);
        expToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        expToggleBtn.setTypeface(AndroidUtilities.bold());
        expToggleBtn.setTextColor(blueText);
        expToggleBtn.setPadding(0, dp(6), 0, dp(4));
        expToggleBtn.setText(hideAnswer ? "Reveal Answer" : (expanded ? "Hide Solution \u25B2" : "View Solution \u25BC"));
        expToggleBtn.setOnClickListener(onToggleExp);
        root.addView(expToggleBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        if (expanded) {
            LinearLayout solBox = new LinearLayout(ctx);
            solBox.setOrientation(LinearLayout.VERTICAL);
            solBox.setPadding(dp(12), dp(10), dp(12), dp(10));
            solBox.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.08f)));

            String yourLabel = ans.isExplicitE()
                    ? "E \u2014 Question Not Attempted (0 penalty)"
                    : (ans.isUnattempted()
                            ? "Unmarked (Blank)"
                            : (ans.selected + (!ans.getLocalizedSelectedText(hi).isEmpty() ? (" \u2014 " + ans.getLocalizedSelectedText(hi)) : "")));
            String corrLabel = ans.correct + (!ans.getLocalizedCorrectText(hi).isEmpty() ? (" \u2014 " + ans.getLocalizedCorrectText(hi)) : "");

            TextView ansSummary = EveAnimatedEmojiHelper.createEmojiTextView(ctx);
            ansSummary.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            ansSummary.setTextColor(black);
            EveAnimatedEmojiHelper.bindText(ansSummary,
                    LocaleController.getString(R.string.EveYourAnswer) + ": " + yourLabel
                            + "\n" + LocaleController.getString(R.string.EveCorrectAnswer) + ": " + corrLabel);
            solBox.addView(ansSummary, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            if (ans.timeTakenSeconds > 0 || avgSecondsPerQ > 0) {
                TextView timeHeader = new TextView(ctx);
                timeHeader.setText("TIME ANALYSIS");
                timeHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                timeHeader.setTypeface(AndroidUtilities.bold());
                timeHeader.setTextColor(accent);
                solBox.addView(timeHeader);

                TextView timeBody = new TextView(ctx);
                String timeText = "Your time: " + (ans.timeTakenSeconds > 0 ? (ans.timeTakenSeconds + "s") : "0s")
                        + (avgSecondsPerQ > 0 ? ("  \u2022  Test avg: " + avgSecondsPerQ + "s / Q") : "");
                timeBody.setText(timeText);
                timeBody.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                timeBody.setTextColor(gray);
                solBox.addView(timeBody, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 8));
            }

            TextView keyPointsHeader = new TextView(ctx);
            keyPointsHeader.setText("KEY POINTS");
            keyPointsHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            keyPointsHeader.setTypeface(AndroidUtilities.bold());
            keyPointsHeader.setTextColor(accent);
            solBox.addView(keyPointsHeader);

            String explanation = ans.getLocalizedExplanation(hi);
            TextView expBody = EveAnimatedEmojiHelper.createEmojiTextView(ctx);
            expBody.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            expBody.setLineSpacing(dp(3), 1f);
            expBody.setTextColor(black);
            EveAnimatedEmojiHelper.bindText(expBody, !explanation.trim().isEmpty()
                    ? explanation
                    : "Detailed explanation is not available for this question.");
            solBox.addView(expBody, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 8));

            if (!ans.explanationImageUrl.isEmpty()) {
                ImageView expImg = new ImageView(ctx);
                expImg.setAdjustViewBounds(true);
                expImg.setMaxHeight(dp(220));
                expImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
                expImg.setContentDescription("Explanation diagram (tap to zoom)");
                EveTestPlayerFragment.bindDiagramImage(hostFragment, expImg, ans.explanationImageUrl);
                solBox.addView(expImg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 8));
            }

            TextView reportInside = new TextView(ctx);
            reportInside.setText("Report an issue with this question");
            reportInside.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            reportInside.setTypeface(AndroidUtilities.bold());
            reportInside.setTextColor(red);
            reportInside.setOnClickListener(v -> onReport.accept(ans));
            solBox.addView(reportInside, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            root.addView(solBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
        }
    }

    private static void bindLeaderboardSummaryHero(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            @Nullable EveExamModels.LeaderboardStats stats,
            String fallbackRankText) {
        Context ctx = root.getContext();
        root.setPadding(dp(18), dp(18), dp(18), dp(18));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int purple = Theme.getColor(Theme.key_color_purple, rp);

        TextView eyebrow = new TextView(ctx);
        eyebrow.setText("LEADERBOARD STANDING");
        eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        eyebrow.setTypeface(AndroidUtilities.bold());
        eyebrow.setTextColor(gray);
        root.addView(eyebrow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        String rankMain;
        if (stats != null && stats.myRank != null && stats.participants > 0) {
            rankMain = "#" + stats.myRank + " / " + stats.participants;
        } else if (!TextUtils.isEmpty(fallbackRankText) && fallbackRankText.contains("Loading")) {
            rankMain = "Loading rank...";
        } else {
            rankMain = "Unranked";
        }

        TextView rankTv = new TextView(ctx);
        rankTv.setText(rankMain);
        rankTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        rankTv.setTypeface(AndroidUtilities.bold());
        rankTv.setTextColor(black);
        root.addView(rankTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout chips = new LinearLayout(ctx);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(chips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        TextView scoreChip = new TextView(ctx);
        scoreChip.setText("Score: " + formatScore(r.score) + " / " + formatScore(r.getScoreDenominator()));
        scoreChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        scoreChip.setTypeface(AndroidUtilities.bold());
        scoreChip.setTextColor(accent);
        scoreChip.setPadding(dp(10), dp(6), dp(10), dp(6));
        scoreChip.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.14f)));
        chips.addView(scoreChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        String pctLabel = (stats != null && stats.myPercentile != null)
                ? String.format(Locale.US, "%.1f%%ile", stats.myPercentile)
                : (r.getAccuracyPercent() + "% Acc");
        TextView pctChip = new TextView(ctx);
        pctChip.setText(pctLabel);
        pctChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        pctChip.setTypeface(AndroidUtilities.bold());
        pctChip.setTextColor(purple);
        pctChip.setPadding(dp(10), dp(6), dp(10), dp(6));
        pctChip.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(purple, 0.14f)));
        chips.addView(pctChip);

        TextView batchLine = new TextView(ctx);
        if (stats != null && stats.participants > 0) {
            batchLine.setText("Topper: " + formatScore(stats.topperScore) + "  \u2022  Batch Avg: " + formatScore(stats.averageScore));
            batchLine.setTextColor(green);
        } else {
            batchLine.setText("Open the full leaderboard to see live participant rankings.");
            batchLine.setTextColor(gray);
        }
        batchLine.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        root.addView(batchLine);
    }

    private static void addSectionHeaderRow(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            String title,
            View.OnClickListener onDetails) {
        Context ctx = root.getContext();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView titleTv = new TextView(ctx);
        titleTv.setText(title);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(black);
        header.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView detailsBtn = new TextView(ctx);
        detailsBtn.setText("View Details \u203A");
        detailsBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        detailsBtn.setTypeface(AndroidUtilities.bold());
        detailsBtn.setTextColor(blue);
        detailsBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        detailsBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(8), Theme.multAlpha(blue, 0.08f), selector));
        detailsBtn.setOnClickListener(onDetails);
        header.addView(detailsBtn);
    }

    private static void addMetricTile(LinearLayout row, String valText, String lblText, int color, int marginH) {
        Context ctx = row.getContext();
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(2), dp(10), dp(2), dp(10));
        col.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(color, 0.10f)));

        TextView val = new TextView(ctx);
        val.setText(valText);
        val.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        val.setTypeface(AndroidUtilities.bold());
        val.setTextColor(color);
        val.setGravity(Gravity.CENTER);
        val.setSingleLine(true);
        col.addView(val);

        TextView lbl = new TextView(ctx);
        lbl.setText(lblText);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        lbl.setTextColor(color);
        lbl.setGravity(Gravity.CENTER);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(lbl);

        row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, marginH, 0, marginH, 0));
    }

    private static void addStandingTile(
            LinearLayout row,
            String label,
            String value,
            int valueColor,
            int black,
            int gray,
            int bgColor) {
        Context ctx = row.getContext();
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(12), dp(10), dp(12), dp(10));
        tile.setBackground(Theme.createRoundRectDrawable(dp(10), bgColor));

        TextView lblTv = new TextView(ctx);
        lblTv.setText(label);
        lblTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        lblTv.setTextColor(gray);
        lblTv.setSingleLine(true);
        lblTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(lblTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        TextView valTv = new TextView(ctx);
        valTv.setText(value);
        valTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        valTv.setTypeface(AndroidUtilities.bold());
        valTv.setTextColor(valueColor != 0 ? valueColor : black);
        valTv.setMaxLines(2);
        tile.addView(valTv);

        row.addView(tile, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1f, 4, 0, 4, 0));
    }

    // ---- Adapters & Factories (zero View/LinearLayout/FrameLayout subclasses) ----

    private interface IntConsumer {
        void accept(int value);
    }

    private interface ReviewCallback {
        void accept(EveExamModels.AttemptAnswerReview ans);
    }

    private interface CardBinder {
        void bind(LinearLayout root, Theme.ResourcesProvider rp);
        String key();
    }

    private static final class PaletteHolder extends RecyclerView.ViewHolder {
        PaletteHolder(@NonNull View itemView) {
            super(itemView);
        }
    }

    private static final class PaletteAdapter extends RecyclerView.Adapter<PaletteHolder> {
        private final List<EveExamModels.AttemptAnswerReview> answers;
        private final int focusedIdx;
        private final Theme.ResourcesProvider rp;
        private final IntConsumer onPick;

        PaletteAdapter(
                List<EveExamModels.AttemptAnswerReview> answers,
                int focusedIdx,
                Theme.ResourcesProvider rp,
                IntConsumer onPick) {
            this.answers = answers;
            this.focusedIdx = focusedIdx;
            this.rp = rp;
            this.onPick = onPick;
        }

        @NonNull
        @Override
        public PaletteHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView tv = new TextView(parent.getContext());
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tv.setTypeface(AndroidUtilities.bold());
            int size = dp(36);
            int margin = dp(4);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(size, size);
            lp.setMargins(margin, margin, margin, margin);
            tv.setLayoutParams(lp);
            return new PaletteHolder(tv);
        }

        @Override
        public void onBindViewHolder(@NonNull PaletteHolder holder, int position) {
            if (position < 0 || position >= answers.size()) return;
            EveExamModels.AttemptAnswerReview ans = answers.get(position);
            TextView tv = (TextView) holder.itemView;
            int qNum = ans != null && ans.number > 0 ? ans.number : (position + 1);
            tv.setText(String.valueOf(qNum));

            int green = Theme.getColor(Theme.key_color_green, rp);
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            int selector = Theme.getColor(Theme.key_listSelector, rp);

            boolean isUnattempted = ans == null || ans.isUnattempted();
            boolean isFocused = position == focusedIdx;
            int fill;
            int textCol;
            if (isUnattempted) {
                fill = isFocused ? Theme.multAlpha(accent, 0.14f) : grayBg;
                textCol = isFocused ? accent : gray;
            } else if (ans.isCorrect()) {
                fill = green;
                textCol = btnText;
            } else {
                fill = red;
                textCol = btnText;
            }
            int stroke = isFocused
                    ? accent
                    : (isUnattempted ? Theme.multAlpha(gray, 0.25f) : Color.TRANSPARENT);
            int strokeW = isFocused ? Math.max(2, dp(2f)) : (isUnattempted ? Math.max(1, dp(1f)) : 0);
            tv.setTextColor(textCol);
            tv.setBackground(EveResultDetailFragment.createRoundedBorderSelectorDrawable(
                    dp(18), fill, stroke, strokeW, selector));

            final int idx = position;
            tv.setOnClickListener(v -> onPick.accept(idx));
        }

        @Override
        public int getItemCount() {
            return answers.size();
        }
    }

    private static final class ResultCardFactory extends UItem.UItemFactory<LinearLayout> {
        static {
            setup(new ResultCardFactory());
        }

        @Override
        public LinearLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            LinearLayout layout = new LinearLayout(context);
            layout.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            layout.setOrientation(LinearLayout.VERTICAL);
            layout.setTag(rp);
            return layout;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (view instanceof LinearLayout && item.object instanceof CardBinder) {
                LinearLayout root = (LinearLayout) view;
                root.removeAllViews();
                Theme.ResourcesProvider rp = root.getTag() instanceof Theme.ResourcesProvider
                        ? (Theme.ResourcesProvider) root.getTag()
                        : null;
                ((CardBinder) item.object).bind(root, rp);
            }
        }

        @Override
        public boolean isClickable() {
            return false;
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            if (!(a.object instanceof CardBinder) || !(b.object instanceof CardBinder)) {
                return Objects.equals(a.object, b.object);
            }
            return TextUtils.equals(((CardBinder) a.object).key(), ((CardBinder) b.object).key());
        }

        static UItem of(int id, CardBinder binder) {
            UItem item = UItem.ofFactory(ResultCardFactory.class);
            item.id = id;
            item.object = binder;
            return item;
        }
    }
}
