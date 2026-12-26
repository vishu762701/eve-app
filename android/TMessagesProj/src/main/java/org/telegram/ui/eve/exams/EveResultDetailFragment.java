/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RoundRectShape;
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
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.BaseCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminUiChrome;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Dedicated Telegram-native drill-down screen for EveTestResultFragment's three
 * "View Details" sections: Statistics, Performance Standing, and Analytics & Insights.
 */
public class EveResultDetailFragment extends BaseFragment {

    public static final int MODE_STATISTICS = 0;
    public static final int MODE_PERFORMANCE = 1;
    public static final int MODE_ANALYTICS = 2;

    private static final int ID_HERO_CARD = 100;
    private static final int ID_DETAIL_CARD = 110;
    private static final int ID_SUMMARY_GRID = 120;
    private static final int ID_HISTORY_CARD = 130;
    private static final int ID_EXPLANATION_CARD = 140;
    private static final int ID_TIME_CHART = 150;
    private static final int ID_SLOWEST_CARD = 160;

    public static final class MarkingBreakdown {
        public final int correctCount;
        public final int wrongCount;
        public final int unattemptedCount;
        public final double marksPerCorrect;
        public final double positiveMarks;
        public final double negativeDeduction;
        public final double netScore;
        public final String negativeRuleLabel;

        public MarkingBreakdown(
                int correctCount,
                int wrongCount,
                int unattemptedCount,
                double marksPerCorrect,
                double positiveMarks,
                double negativeDeduction,
                double netScore,
                String negativeRuleLabel) {
            this(correctCount, wrongCount, unattemptedCount, marksPerCorrect, positiveMarks,
                    negativeDeduction, negativeDeduction, 0.0, unattemptedCount, 0,
                    false, false, 10.0, netScore, marksPerCorrect * Math.max(1, correctCount + wrongCount + unattemptedCount),
                    negativeRuleLabel);
        }

        public final double wrongDeduction;
        public final double blankDeduction;
        public final double explicitEDeduction;
        public final int unmarkedCount;
        public final int explicitECount;
        public final boolean omrFifthOptionEnabled;
        public final boolean disqualifiedBlankRule;
        public final double disqualifyBlankPct;
        public final double maxScore;
        public final boolean hasAuthoritativeWrongPenalty;
        public final boolean hasAuthoritativeBlankPenalty;
        public final boolean hasAuthoritativeExplicitEPenalty;
        public final boolean hasExplicitECount;
        public final boolean hasUnmarkedCount;
        public final String explicitEPenaltyText;
        public final boolean isLegacyFallback;

        public MarkingBreakdown(
                int correctCount,
                int wrongCount,
                int unattemptedCount,
                double marksPerCorrect,
                double positiveMarks,
                double totalDeduction,
                double wrongDeduction,
                double blankDeduction,
                int unmarkedCount,
                int explicitECount,
                boolean omrFifthOptionEnabled,
                boolean disqualifiedBlankRule,
                double disqualifyBlankPct,
                double netScore,
                double maxScore,
                String negativeRuleLabel) {
            this(correctCount, wrongCount, unattemptedCount, marksPerCorrect, positiveMarks,
                    totalDeduction, wrongDeduction, blankDeduction, 0.0,
                    unmarkedCount, explicitECount, omrFifthOptionEnabled, disqualifiedBlankRule,
                    disqualifyBlankPct, netScore, maxScore, negativeRuleLabel,
                    true, true, false, true, true, "0", false);
        }

        public MarkingBreakdown(
                int correctCount,
                int wrongCount,
                int unattemptedCount,
                double marksPerCorrect,
                double positiveMarks,
                double totalDeduction,
                double wrongDeduction,
                double blankDeduction,
                double explicitEDeduction,
                int unmarkedCount,
                int explicitECount,
                boolean omrFifthOptionEnabled,
                boolean disqualifiedBlankRule,
                double disqualifyBlankPct,
                double netScore,
                double maxScore,
                String negativeRuleLabel,
                boolean hasAuthoritativeWrongPenalty,
                boolean hasAuthoritativeBlankPenalty,
                boolean hasAuthoritativeExplicitEPenalty,
                boolean hasExplicitECount,
                boolean hasUnmarkedCount,
                @Nullable String explicitEPenaltyText,
                boolean isLegacyFallback) {
            this.correctCount = correctCount;
            this.wrongCount = wrongCount;
            this.unattemptedCount = unattemptedCount;
            this.marksPerCorrect = marksPerCorrect;
            this.positiveMarks = positiveMarks;
            this.negativeDeduction = totalDeduction;
            this.wrongDeduction = wrongDeduction;
            this.blankDeduction = blankDeduction;
            this.explicitEDeduction = explicitEDeduction;
            this.unmarkedCount = unmarkedCount;
            this.explicitECount = explicitECount;
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            this.disqualifiedBlankRule = disqualifiedBlankRule;
            this.disqualifyBlankPct = disqualifyBlankPct;
            this.netScore = netScore;
            this.maxScore = maxScore;
            this.negativeRuleLabel = negativeRuleLabel != null ? negativeRuleLabel : "";
            this.hasAuthoritativeWrongPenalty = hasAuthoritativeWrongPenalty;
            this.hasAuthoritativeBlankPenalty = hasAuthoritativeBlankPenalty;
            this.hasAuthoritativeExplicitEPenalty = hasAuthoritativeExplicitEPenalty;
            this.hasExplicitECount = hasExplicitECount;
            this.hasUnmarkedCount = hasUnmarkedCount;
            this.explicitEPenaltyText = explicitEPenaltyText != null && !explicitEPenaltyText.trim().isEmpty()
                    ? explicitEPenaltyText.trim()
                    : "0";
            this.isLegacyFallback = isLegacyFallback;
        }
    }

    public static final class HistoricalSummary {
        public final int attemptsCount;
        public final double bestScore;
        public final double averageScore;
        public final boolean hasMultipleAttempts;

        public HistoricalSummary(int attemptsCount, double bestScore, double averageScore, boolean hasMultipleAttempts) {
            this.attemptsCount = attemptsCount;
            this.bestScore = bestScore;
            this.averageScore = averageScore;
            this.hasMultipleAttempts = hasMultipleAttempts;
        }
    }

    public static final class TopicBreakdown {
        public final String topic;
        public final int totalCount;
        public final int attemptedCount;
        public final int correctCount;
        public final int wrongCount;
        public final int unattemptedCount;
        public final int accuracyPercent;
        public final int avgTimeSeconds;

        public TopicBreakdown(
                String topic,
                int totalCount,
                int attemptedCount,
                int correctCount,
                int wrongCount,
                int unattemptedCount,
                int accuracyPercent,
                int avgTimeSeconds) {
            this.topic = topic != null ? topic : "";
            this.totalCount = totalCount;
            this.attemptedCount = attemptedCount;
            this.correctCount = correctCount;
            this.wrongCount = wrongCount;
            this.unattemptedCount = unattemptedCount;
            this.accuracyPercent = accuracyPercent;
            this.avgTimeSeconds = avgTimeSeconds;
        }
    }

    public static MarkingBreakdown computeMarkingBreakdown(
            @NonNull EveExamModels.AttemptResult result,
            @Nullable EveExamModels.ExamSummary exam) {
        boolean hasSnapshotMpq = result.hasAuthoritativeSnapshot
                && result.markingRules != null
                && result.markingRules.hasMarksPerQuestion;
        double marksPerCorrect = hasSnapshotMpq
                ? result.marksPerQuestion
                : (result.marksPerQuestion > 0.0
                        ? result.marksPerQuestion
                        : (exam != null && exam.marksPerQuestion > 0.0 ? exam.marksPerQuestion : 1.0));
        double positiveMarks = result.hasPositiveTotal
                ? Math.max(0.0, result.positiveTotal)
                : (result.positiveTotal > 0.0 || result.correct == 0
                        ? Math.max(0.0, result.positiveTotal)
                        : (result.correct * marksPerCorrect));
        double blankDed = Math.max(0.0, result.blankPenaltyTotal);
        double explicitEDed = Math.max(0.0, result.explicitEPenaltyTotal);
        boolean legacyFallback = false;
        double wrongDed;
        if (result.hasWrongPenaltyTotal) {
            wrongDed = Math.max(0.0, result.wrongPenaltyTotal);
        } else if (result.wrongPenaltyTotal > 0.0 || result.wrong == 0) {
            wrongDed = Math.max(0.0, result.wrongPenaltyTotal);
        } else if (result.omrFifthOptionEnabled && result.explicitECount > 0 && !result.hasExplicitEPenaltyTotal) {
            // Do not reclassify an unknown Option E deduction as a wrong-answer deduction.
            wrongDed = 0.0;
            legacyFallback = true;
        } else {
            wrongDed = Math.max(0.0, positiveMarks - result.score - blankDed - explicitEDed);
            legacyFallback = true;
        }
        double totalDed = Math.max(0.0, wrongDed + blankDed + explicitEDed);

        boolean hasSnapshotWrongRule = result.hasAuthoritativeSnapshot
                && result.markingRules != null
                && result.markingRules.hasWrongPenalty;
        String rawRule;
        if (hasSnapshotWrongRule) {
            // Honor frozen authoritative rule strictly (explicit "0" must never fall back to exam defaults).
            rawRule = result.wrongPenaltyText;
        } else if (EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(result.wrongPenaltyText)) {
            rawRule = result.wrongPenaltyText.trim();
        } else {
            rawRule = (exam != null && exam.negativeMarkingText != null) ? exam.negativeMarkingText.trim() : "";
        }

        String ruleLabel;
        if (EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(rawRule)) {
            ruleLabel = (rawRule.startsWith("-") ? rawRule : ("-" + rawRule)) + " / wrong";
        } else if (!hasSnapshotWrongRule && wrongDed > 0.001 && result.wrong > 0) {
            ruleLabel = "-" + formatScore(wrongDed / result.wrong) + " / wrong";
        } else {
            ruleLabel = "No negative marking";
        }
        if (result.omrFifthOptionEnabled && EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(result.blankPenaltyText)) {
            ruleLabel += " \u2022 -" + result.blankPenaltyText + " / blank";
        }
        if (result.omrFifthOptionEnabled && EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(result.explicitEPenaltyText)) {
            ruleLabel += " \u2022 -" + result.explicitEPenaltyText + " / Option E";
        }
        double maxSc = result.getScoreDenominator();
        return new MarkingBreakdown(
                result.correct,
                result.wrong,
                result.unattempted,
                marksPerCorrect,
                positiveMarks,
                totalDed,
                wrongDed,
                blankDed,
                explicitEDed,
                result.unmarkedCount,
                result.explicitECount,
                result.omrFifthOptionEnabled,
                result.disqualifiedBlankRule,
                result.disqualifyBlankPct,
                result.score,
                maxSc,
                ruleLabel,
                result.hasWrongPenaltyTotal,
                result.hasBlankPenaltyTotal,
                result.hasExplicitEPenaltyTotal,
                result.hasExplicitECount,
                result.hasUnmarkedCount,
                result.explicitEPenaltyText,
                legacyFallback);
    }

    public static HistoricalSummary computeHistoricalSummary(
            @Nullable List<EveExamModels.AttemptResult> history,
            @NonNull EveExamModels.AttemptResult current,
            @Nullable String attemptKey) {
        String keyNorm = attemptKey != null ? attemptKey.trim() : "";
        String examNorm = current.examId != null ? current.examId.trim() : "";
        double best = current.score;
        double sum = 0.0;
        int count = 0;
        boolean currentSeen = false;

        if (history != null) {
            for (EveExamModels.AttemptResult item : history) {
                if (item == null) {
                    continue;
                }
                String itemExam = item.examId != null ? item.examId.trim() : "";
                boolean matches = (!keyNorm.isEmpty() && keyNorm.equals(itemExam))
                        || (!examNorm.isEmpty() && examNorm.equals(itemExam));
                if (!matches) {
                    continue;
                }
                count++;
                sum += item.score;
                if (item.score > best) {
                    best = item.score;
                }
                if ((!current.attemptId.isEmpty() && current.attemptId.equals(item.attemptId))
                        || (current.timestampMs > 0 && current.timestampMs == item.timestampMs
                        && Math.abs(current.score - item.score) < 0.001)) {
                    currentSeen = true;
                }
            }
        }
        if (!currentSeen) {
            count++;
            sum += current.score;
            if (current.score > best) {
                best = current.score;
            }
        }
        double avg = count > 0 ? (sum / count) : current.score;
        return new HistoricalSummary(count, best, avg, count > 1);
    }

    public static List<TopicBreakdown> buildTopicBreakdowns(@Nullable List<EveExamModels.AttemptAnswerReview> answers) {
        if (answers == null || answers.isEmpty()) {
            return Collections.emptyList();
        }
        boolean anyTopic = false;
        for (EveExamModels.AttemptAnswerReview ans : answers) {
            if (ans != null && !TextUtils.isEmpty(ans.topic) && !ans.topic.trim().isEmpty()) {
                anyTopic = true;
                break;
            }
        }
        if (!anyTopic) {
            return Collections.emptyList();
        }

        Map<String, int[]> agg = new LinkedHashMap<>();
        for (EveExamModels.AttemptAnswerReview ans : answers) {
            if (ans == null) {
                continue;
            }
            String topic = ans.topic != null && !ans.topic.trim().isEmpty() ? ans.topic.trim() : "General";
            int[] bucket = agg.get(topic);
            if (bucket == null) {
                bucket = new int[5]; // [total, attempted, correct, wrong, timeSec]
                agg.put(topic, bucket);
            }
            bucket[0]++;
            if (!ans.isUnattempted()) {
                bucket[1]++;
                if (ans.isCorrect()) {
                    bucket[2]++;
                } else {
                    bucket[3]++;
                }
            }
            bucket[4] += Math.max(0, ans.timeTakenSeconds);
        }

        List<TopicBreakdown> list = new ArrayList<>(agg.size());
        for (Map.Entry<String, int[]> entry : agg.entrySet()) {
            int[] b = entry.getValue();
            int total = b[0];
            int attempted = b[1];
            int correct = b[2];
            int wrong = b[3];
            int unattempted = Math.max(0, total - attempted);
            int acc = attempted > 0 ? Math.round((correct * 100f) / attempted) : 0;
            int avgTime = total > 0 ? Math.round(b[4] / (float) total) : 0;
            list.add(new TopicBreakdown(entry.getKey(), total, attempted, correct, wrong, unattempted, acc, avgTime));
        }

        Collections.sort(list, new Comparator<TopicBreakdown>() {
            @Override
            public int compare(TopicBreakdown a, TopicBreakdown b) {
                int c = Integer.compare(a.accuracyPercent, b.accuracyPercent);
                if (c != 0) return c;
                c = Integer.compare(b.wrongCount, a.wrongCount);
                if (c != 0) return c;
                return a.topic.compareToIgnoreCase(b.topic);
            }
        });
        return list;
    }

    public static List<EveExamModels.AttemptAnswerReview> buildSlowestQuestions(
            @Nullable List<EveExamModels.AttemptAnswerReview> answers,
            int limit) {
        if (answers == null || answers.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        List<EveExamModels.AttemptAnswerReview> timed = new ArrayList<>();
        for (EveExamModels.AttemptAnswerReview ans : answers) {
            if (ans != null && ans.timeTakenSeconds > 0) {
                timed.add(ans);
            }
        }
        if (timed.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.sort(timed, new Comparator<EveExamModels.AttemptAnswerReview>() {
            @Override
            public int compare(EveExamModels.AttemptAnswerReview a, EveExamModels.AttemptAnswerReview b) {
                int c = Integer.compare(b.timeTakenSeconds, a.timeTakenSeconds);
                if (c != 0) return c;
                return Integer.compare(a.number, b.number);
            }
        });
        if (timed.size() > limit) {
            return new ArrayList<>(timed.subList(0, limit));
        }
        return timed;
    }

    public static String formatScore(double score) {
        if (Math.abs(score - Math.rint(score)) < 0.001) {
            return String.valueOf((long) Math.rint(score));
        }
        return String.format(Locale.US, "%.2f", score);
    }

    public static String formatDuration(int seconds) {
        int safe = Math.max(0, seconds);
        int mins = safe / 60;
        int secs = safe % 60;
        return String.format(Locale.US, "%dm %02ds", mins, secs);
    }

    public static int computeScorePercent(@NonNull EveExamModels.AttemptResult result) {
        double denom = result.getScoreDenominator();
        if (denom > 0.0) {
            return Math.max(0, Math.min(100, (int) Math.round((result.score * 100.0) / denom)));
        }
        return Math.max(0, result.getAccuracyPercent());
    }

    public static Drawable createRoundedBorderDrawable(int radiusPx, int fillColor, int strokeColor, int strokeWidthPx) {
        float[] outer = new float[] { radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx };
        ShapeDrawable fill = new ShapeDrawable(new RoundRectShape(outer, null, null));
        fill.getPaint().setColor(fillColor);
        if (strokeWidthPx <= 0 || Color.alpha(strokeColor) == 0) {
            return fill;
        }
        float innerR = Math.max(0f, radiusPx - strokeWidthPx);
        float[] inner = new float[] { innerR, innerR, innerR, innerR, innerR, innerR, innerR, innerR };
        RectF inset = new RectF(strokeWidthPx, strokeWidthPx, strokeWidthPx, strokeWidthPx);
        ShapeDrawable ring = new ShapeDrawable(new RoundRectShape(outer, inset, inner));
        ring.getPaint().setColor(strokeColor);
        return new LayerDrawable(new Drawable[] { fill, ring });
    }

    public static Drawable createRoundedBorderSelectorDrawable(
            int radiusPx, int fillColor, int strokeColor, int strokeWidthPx, int rippleColor) {
        Drawable content = createRoundedBorderDrawable(radiusPx, fillColor, strokeColor, strokeWidthPx);
        float[] radii = new float[] { radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx };
        ShapeDrawable mask = new ShapeDrawable(new RoundRectShape(radii, null, null));
        mask.getPaint().setColor(Color.WHITE);
        return new BaseCell.RippleDrawableSafe(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private final int mode;
    @Nullable private final EveExamModels.ExamSummary exam;
    @Nullable private final EveExamModels.GeneratedTestSummary test;
    private final String attemptKey;
    @Nullable private final EveExamModels.AttemptResult result;
    @Nullable private EveExamModels.LeaderboardStats leaderboardStats;
    private List<EveExamModels.AttemptResult> historyList = Collections.emptyList();
    private UniversalRecyclerView listView;
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadDeferredPerformanceData);

    public EveResultDetailFragment(
            int mode,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            @Nullable String attemptKey,
            @Nullable EveExamModels.AttemptResult result,
            @Nullable EveExamModels.LeaderboardStats leaderboardStats) {
        this.mode = mode;
        this.exam = exam;
        this.test = test;
        this.attemptKey = attemptKey != null ? attemptKey.trim() : (result != null ? result.examId : "");
        this.result = result;
        this.leaderboardStats = leaderboardStats;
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

        String titleStr;
        if (mode == MODE_STATISTICS) {
            titleStr = "Statistics Breakdown";
        } else if (mode == MODE_PERFORMANCE) {
            titleStr = "Performance Standing";
        } else {
            titleStr = "Analytics & Insights";
        }
        String rawSub = result != null && !TextUtils.isEmpty(result.examName) ? result.examName : (test != null ? test.getDisplayTitle() : null);
        String sub = !TextUtils.isEmpty(rawSub) ? rawSub : null;

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                titleStr,
                sub,
                true,
                this::fillItems,
                null,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                this::forceRefreshTheme
        );
        listView = chrome.listView;
        fragmentView = chrome.rootView;

        if (mode == MODE_PERFORMANCE) {
            try {
                historyList = EveExamRepository.getInstance().getCachedAttemptHistory();
            } catch (Throwable ignored) {
            }
            initialRefreshGate.scheduleAfterCreate(this);
        }

        return chrome.rootView;
    }

    private void loadDeferredPerformanceData() {
        if (destroyed || mode != MODE_PERFORMANCE) {
            return;
        }
        if (leaderboardStats == null && !TextUtils.isEmpty(attemptKey)) {
            EveExamRepository.getInstance().loadLeaderboard(attemptKey, (bundle, err) -> {
                if (destroyed) return;
                if (bundle != null && bundle.stats != null) {
                    leaderboardStats = bundle.stats;
                    updateList();
                }
            });
        }
        if (historyList.isEmpty()) {
            EveExamRepository.getInstance().loadAttemptHistory((list, err) -> {
                if (destroyed) return;
                if (list != null && !list.isEmpty()) {
                    historyList = list;
                    updateList();
                }
            });
        }
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void forceRefreshTheme() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.notifyDataSetChanged();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        if (result == null) {
            items.add(UItem.asShadow("Result details unavailable."));
            return;
        }

        if (mode == MODE_STATISTICS) {
            fillStatisticsItems(items);
        } else if (mode == MODE_PERFORMANCE) {
            fillPerformanceItems(items);
        } else {
            fillAnalyticsItems(items);
        }
        items.add(UItem.asShadow(null));
    }

    private void fillStatisticsItems(ArrayList<UItem> items) {
        EveExamModels.ExamSummary resolvedExam = resolveExamSummary();
        MarkingBreakdown breakdown = computeMarkingBreakdown(result, resolvedExam);
        items.add(CardFactory.of(ID_HERO_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildScoreHero(root, rp, result);
            }

            @Override
            public String key() {
                return "stat_hero_" + result.score + "_" + result.total;
            }
        }));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Marking Scheme Breakdown"));
        items.add(CardFactory.of(ID_DETAIL_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildMarkingBreakdownCard(root, rp, breakdown, result.total);
            }

            @Override
            public String key() {
                return "stat_marking_" + breakdown.netScore + "_" + breakdown.negativeDeduction;
            }
        }));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Question Summary"));
        items.add(CardFactory.of(ID_SUMMARY_GRID, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildFourTileSummary(root, rp, result);
            }

            @Override
            public String key() {
                return "stat_grid_" + result.correct + "_" + result.wrong + "_" + result.unattempted;
            }
        }));
    }

    private void fillPerformanceItems(ArrayList<UItem> items) {
        final EveExamModels.LeaderboardStats stats = leaderboardStats;
        items.add(CardFactory.of(ID_HERO_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildRankHeroCard(root, rp, result, stats);
            }

            @Override
            public String key() {
                String r = stats != null && stats.myRank != null ? String.valueOf(stats.myRank) : "none";
                int p = stats != null ? stats.participants : -1;
                return "perf_hero_" + r + "_" + p;
            }
        }));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Batch Comparison"));
        items.add(CardFactory.of(ID_DETAIL_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildBatchComparisonCard(root, rp, result, stats);
            }

            @Override
            public String key() {
                String t = stats != null ? (stats.topperScore + "_" + stats.averageScore) : "nostats";
                return "perf_batch_" + result.score + "_" + t;
            }
        }));
        items.add(UItem.asShadow(null));

        HistoricalSummary hist = computeHistoricalSummary(historyList, result, attemptKey);
        items.add(UItem.asHeader("Historical Best & Average"));
        items.add(CardFactory.of(ID_HISTORY_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildHistoryCard(root, rp, hist, result.total);
            }

            @Override
            public String key() {
                return "perf_hist_" + hist.attemptsCount + "_" + hist.bestScore + "_" + hist.averageScore;
            }
        }));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("How Standing Is Calculated"));
        items.add(CardFactory.of(ID_EXPLANATION_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildStandingExplanationCard(root, rp);
            }

            @Override
            public String key() {
                return "perf_explain";
            }
        }));
    }

    private void fillAnalyticsItems(ArrayList<UItem> items) {
        final List<TopicBreakdown> topics = buildTopicBreakdowns(result.answers);
        items.add(UItem.asHeader("Topic-Wise Accuracy (Weakest First)"));
        items.add(CardFactory.of(ID_DETAIL_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildTopicsCard(root, rp, topics);
            }

            @Override
            public String key() {
                return "ana_topics_" + topics.size() + "_" + result.answers.size();
            }
        }));
        items.add(UItem.asShadow(null));

        if (result.answers != null && !result.answers.isEmpty()) {
            items.add(UItem.asHeader("Time Per Question Pace Chart"));
            items.add(EveQuestionTimeChartView.Factory.of(ID_TIME_CHART, result.answers));
            items.add(UItem.asShadow(null));
        }

        final List<EveExamModels.AttemptAnswerReview> slowest = buildSlowestQuestions(result.answers, 5);
        items.add(UItem.asHeader("Slowest Questions"));
        items.add(CardFactory.of(ID_SLOWEST_CARD, new CardBinder() {
            @Override
            public void bind(LinearLayout root, Theme.ResourcesProvider rp) {
                buildSlowestQuestionsCard(root, rp, slowest);
            }

            @Override
            public String key() {
                return "ana_slow_" + slowest.size();
            }
        }));
    }

    @Nullable
    private EveExamModels.ExamSummary resolveExamSummary() {
        if (exam != null) {
            return exam;
        }
        try {
            EveExamModels.ExamSummary found = EveExamRepository.getInstance().findExamSummary(attemptKey);
            if (found == null && result != null && !TextUtils.isEmpty(result.examId)) {
                found = EveExamRepository.getInstance().findExamSummary(result.examId);
            }
            return found;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void buildScoreHero(LinearLayout root, Theme.ResourcesProvider rp, EveExamModels.AttemptResult r) {
        root.setPadding(dp(18), dp(18), dp(18), dp(18));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        TextView eyebrow = new TextView(root.getContext());
        eyebrow.setText("TOTAL SCORE");
        eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        eyebrow.setTypeface(AndroidUtilities.bold());
        eyebrow.setTextColor(gray);
        root.addView(eyebrow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        LinearLayout row = new LinearLayout(root.getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView scoreTv = new TextView(root.getContext());
        scoreTv.setText(formatScore(r.score) + " / " + formatScore(r.getScoreDenominator()));
        scoreTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 28);
        scoreTv.setTypeface(AndroidUtilities.bold());
        scoreTv.setTextColor(black);
        row.addView(scoreTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView pctBadge = new TextView(root.getContext());
        pctBadge.setText(computeScorePercent(r) + "% Score");
        pctBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        pctBadge.setTypeface(AndroidUtilities.bold());
        pctBadge.setTextColor(accent);
        pctBadge.setPadding(dp(12), dp(6), dp(12), dp(6));
        pctBadge.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.14f)));
        row.addView(pctBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView meta = new TextView(root.getContext());
        meta.setText(LocaleController.getString(R.string.EveTimeTaken) + ": " + formatDuration(r.timeTakenSeconds)
                + (r.counted == 0 ? "  \u2022  Extra Attempt" : ""));
        meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        meta.setTextColor(gray);
        root.addView(meta);
    }

    private static void buildMarkingBreakdownCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            MarkingBreakdown b,
            int totalQuestions) {
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        addKeyValueRow(root, "Correct Answers (" + b.correctCount + " \u00d7 +" + formatScore(b.marksPerCorrect) + ")",
                "+" + formatScore(b.positiveMarks), green, rp);
        addKeyValueRow(root, "Wrong Answer Penalty (" + b.wrongCount + " wrong)",
                b.wrongDeduction > 0.001
                        ? ("-" + formatScore(b.wrongDeduction))
                        : (b.hasAuthoritativeWrongPenalty || !b.isLegacyFallback || b.wrongCount == 0 ? "0" : "\u2014"),
                b.wrongDeduction > 0.001 ? red : gray, rp);
        if (b.omrFifthOptionEnabled || b.blankDeduction > 0.001 || b.explicitEDeduction > 0.001 || b.explicitECount > 0) {
            String eCountLabel = b.hasExplicitECount ? String.valueOf(b.explicitECount) : "\u2014";
            String eDedLabel = b.explicitEDeduction > 0.001
                    ? ("-" + formatScore(b.explicitEDeduction))
                    : (b.hasAuthoritativeExplicitEPenalty || b.explicitECount == 0 ? "0" : "\u2014");
            addKeyValueRow(root, "Option E Marked (" + eCountLabel + ")", eDedLabel,
                    b.explicitEDeduction > 0.001 ? red : gray, rp);
            String uCountLabel = b.hasUnmarkedCount ? String.valueOf(b.unmarkedCount) : "\u2014";
            addKeyValueRow(root, "Blank / Unmarked Penalty (" + uCountLabel + " blank)",
                    b.blankDeduction > 0.001 ? ("-" + formatScore(b.blankDeduction)) : "0",
                    b.blankDeduction > 0.001 ? red : gray, rp);
            if (b.disqualifiedBlankRule) {
                addKeyValueRow(root, "OMR Disqualification Check",
                        "Triggered (>" + EveAdminModels.MarkingRules.formatCompactNumber(b.disqualifyBlankPct) + "% blank)",
                        red, rp, true);
            }
        } else {
            addKeyValueRow(root, "Unattempted Questions (" + b.unattemptedCount + ")", "0", gray, rp);
        }
        addKeyValueRow(root, "Rule Applied", b.negativeRuleLabel, gray, rp);

        View sep = new View(root.getContext());
        sep.setBackgroundColor(divider);
        root.addView(sep, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 8, 0, 8));

        double denom = b.maxScore > 0.0 ? b.maxScore : totalQuestions;
        addKeyValueRow(root, "Final Net Score", formatScore(b.netScore) + " / " + formatScore(denom), accent, rp, true);
    }

    private static void buildFourTileSummary(LinearLayout root, Theme.ResourcesProvider rp, EveExamModels.AttemptResult r) {
        root.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout row = new LinearLayout(root.getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        addTile(row, String.valueOf(r.correct), LocaleController.getString(R.string.EveCorrect), green);
        addTile(row, String.valueOf(r.wrong), LocaleController.getString(R.string.EveWrong), red);
        addTile(row, String.valueOf(r.unattempted), LocaleController.getString(R.string.EveUnattempted), gray);
        addTile(row, r.getAccuracyPercent() + "%", "Accuracy", accent);
    }

    private static void buildRankHeroCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            @Nullable EveExamModels.LeaderboardStats stats) {
        root.setPadding(dp(18), dp(18), dp(18), dp(18));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        TextView eyebrow = new TextView(root.getContext());
        eyebrow.setText("OVERALL RANK");
        eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        eyebrow.setTypeface(AndroidUtilities.bold());
        eyebrow.setTextColor(gray);
        root.addView(eyebrow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        LinearLayout row = new LinearLayout(root.getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        String rankMain;
        String pctText;
        if (stats != null && stats.myRank != null && stats.participants > 0) {
            rankMain = "#" + stats.myRank + " / " + stats.participants;
            pctText = stats.myPercentile != null
                    ? String.format(Locale.US, "%.1f%%ile", stats.myPercentile)
                    : "Ranked";
        } else if (stats != null) {
            rankMain = "Unranked";
            pctText = stats.participants + " participants";
        } else {
            rankMain = "Syncing...";
            pctText = "Fetching rank";
        }

        TextView rankTv = new TextView(root.getContext());
        rankTv.setText(rankMain);
        rankTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        rankTv.setTypeface(AndroidUtilities.bold());
        rankTv.setTextColor(black);
        row.addView(rankTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView chip = new TextView(root.getContext());
        chip.setText(pctText);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setTextColor(accent);
        chip.setPadding(dp(12), dp(6), dp(12), dp(6));
        chip.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.14f)));
        row.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView sub = new TextView(root.getContext());
        sub.setText("Your Score: " + formatScore(r.score) + " / " + r.total + "  \u2022  Accuracy: " + r.getAccuracyPercent() + "%");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        sub.setTextColor(gray);
        root.addView(sub);
    }

    private static void buildBatchComparisonCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            EveExamModels.AttemptResult r,
            @Nullable EveExamModels.LeaderboardStats stats) {
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

        double denom = Math.max(1.0, r.total > 0 ? r.total : (stats != null ? Math.max(1.0, stats.topperScore) : 1.0));
        if (stats != null && stats.topperScore > denom) {
            denom = stats.topperScore;
        }

        addComparisonBar(root, rp, "Your Score", formatScore(r.score) + " / " + r.total,
                Math.max(0f, Math.min(1f, (float) (r.score / denom))), accent);

        if (stats != null && stats.participants > 0) {
            addComparisonBar(root, rp, "Batch Average", formatScore(stats.averageScore) + " / " + r.total,
                    Math.max(0f, Math.min(1f, (float) (stats.averageScore / denom))), orange);
            addComparisonBar(root, rp, "Topper Score", formatScore(stats.topperScore) + " / " + r.total,
                    Math.max(0f, Math.min(1f, (float) (stats.topperScore / denom))), green);
        } else {
            TextView note = new TextView(root.getContext());
            note.setText("Batch average and topper comparison appear once leaderboard data syncs.");
            note.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            note.setTextColor(gray);
            root.addView(note, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }
    }

    private static void buildHistoryCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            HistoricalSummary hist,
            int total) {
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

        addKeyValueRow(root, "Historical Best", formatScore(hist.bestScore) + " / " + total, green, rp);
        addKeyValueRow(root, "Historical Average", formatScore(hist.averageScore) + " / " + total, accent, rp);
        addKeyValueRow(root, "Recorded Attempts", String.valueOf(hist.attemptsCount), gray, rp);
    }

    private static void buildStandingExplanationCard(LinearLayout root, Theme.ResourcesProvider rp) {
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

        String[] lines = new String[] {
                "\u2022 Rank: Ordered by highest net score across counted first attempts, with faster completion time breaking ties.",
                "\u2022 Percentile: Measures the percentage of batch participants whose score is at or below yours.",
                "\u2022 Dynamic Auto-Cutoff: Live category thresholds (General, OBC, EWS, SC, ST) calibrate automatically from participant scores unless an admin override is configured."
        };
        for (int i = 0; i < lines.length; i++) {
            TextView tv = new TextView(root.getContext());
            tv.setText(lines[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            tv.setLineSpacing(dp(3), 1f);
            tv.setTextColor(i == 0 ? black : gray);
            root.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, i == lines.length - 1 ? 0 : 8));
        }
    }

    private static void buildTopicsCard(LinearLayout root, Theme.ResourcesProvider rp, List<TopicBreakdown> topics) {
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);

        if (topics.isEmpty()) {
            TextView empty = new TextView(root.getContext());
            empty.setText("Topic tags were not attached to questions in this test.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            empty.setTextColor(gray);
            root.addView(empty);
            return;
        }

        for (int i = 0; i < topics.size(); i++) {
            TopicBreakdown tb = topics.get(i);
            int tierColor = tb.accuracyPercent >= 75 ? green : (tb.accuracyPercent >= 45 ? orange : red);
            String title = tb.topic + " (" + tb.correctCount + "/" + tb.attemptedCount + " right"
                    + (tb.avgTimeSeconds > 0 ? (" \u2022 " + tb.avgTimeSeconds + "s/Q") : "") + ")";
            addComparisonBar(root, rp, title, tb.accuracyPercent + "%",
                    Math.max(0f, Math.min(1f, tb.accuracyPercent / 100f)), tierColor);
            if (i == topics.size() - 1) {
                TextView hint = new TextView(root.getContext());
                hint.setText("Sorted weakest first so you know what to revise next.");
                hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                hint.setTextColor(black);
                hint.setAlpha(0.6f);
                root.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
            }
        }
    }

    private static void buildSlowestQuestionsCard(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            List<EveExamModels.AttemptAnswerReview> slowest) {
        root.setPadding(dp(16), dp(14), dp(16), dp(14));
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        if (slowest.isEmpty()) {
            TextView empty = new TextView(root.getContext());
            empty.setText("Per-question timing data is not available for this attempt.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            empty.setTextColor(gray);
            root.addView(empty);
            return;
        }

        for (int i = 0; i < slowest.size(); i++) {
            EveExamModels.AttemptAnswerReview ans = slowest.get(i);
            LinearLayout row = new LinearLayout(root.getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(7), 0, dp(7));
            root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            String statusLabel = ans.isUnattempted() ? "Skipped" : (ans.isCorrect() ? "Correct" : "Wrong");
            int statusColor = ans.isUnattempted() ? gray : (ans.isCorrect() ? green : red);

            TextView left = new TextView(root.getContext());
            left.setText("Q" + ans.number + ": " + ans.timeTakenSeconds + "s \u2022 " + statusLabel
                    + (!ans.topic.trim().isEmpty() ? (" (" + ans.topic.trim() + ")") : ""));
            left.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            left.setTextColor(black);
            row.addView(left, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            TextView badge = new TextView(root.getContext());
            badge.setText(statusLabel);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            badge.setTypeface(AndroidUtilities.bold());
            badge.setTextColor(statusColor);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            badge.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(statusColor, 0.14f)));
            row.addView(badge);

            if (i < slowest.size() - 1) {
                View sep = new View(root.getContext());
                sep.setBackgroundColor(divider);
                root.addView(sep, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
            }
        }
    }

    private static void addTile(LinearLayout row, String value, String label, int color) {
        LinearLayout col = new LinearLayout(row.getContext());
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(6), dp(10), dp(6), dp(10));
        col.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(color, 0.10f)));

        TextView val = new TextView(row.getContext());
        val.setText(value);
        val.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        val.setTypeface(AndroidUtilities.bold());
        val.setTextColor(color);
        val.setGravity(Gravity.CENTER);
        col.addView(val);

        TextView lbl = new TextView(row.getContext());
        lbl.setText(label);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        lbl.setTextColor(color);
        lbl.setGravity(Gravity.CENTER);
        col.addView(lbl);

        row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 3, 0, 3, 0));
    }

    private static void addKeyValueRow(
            LinearLayout root,
            String keyText,
            String valueText,
            int valueColor,
            Theme.ResourcesProvider rp) {
        addKeyValueRow(root, keyText, valueText, valueColor, rp, false);
    }

    private static void addKeyValueRow(
            LinearLayout root,
            String keyText,
            String valueText,
            int valueColor,
            Theme.ResourcesProvider rp,
            boolean boldKey) {
        LinearLayout row = new LinearLayout(root.getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView kTv = new TextView(root.getContext());
        kTv.setText(keyText);
        kTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, boldKey ? 14.5f : 13.5f);
        if (boldKey) kTv.setTypeface(AndroidUtilities.bold());
        kTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        row.addView(kTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        TextView vTv = new TextView(root.getContext());
        vTv.setText(valueText);
        vTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, boldKey ? 15f : 13.5f);
        vTv.setTypeface(AndroidUtilities.bold());
        vTv.setTextColor(valueColor);
        row.addView(vTv);
    }

    private static void addComparisonBar(
            LinearLayout root,
            Theme.ResourcesProvider rp,
            String label,
            String value,
            float fraction,
            int barColor) {
        LinearLayout header = new LinearLayout(root.getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 4));

        TextView lblTv = new TextView(root.getContext());
        lblTv.setText(label);
        lblTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        lblTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        header.addView(lblTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        TextView valTv = new TextView(root.getContext());
        valTv.setText(value);
        valTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        valTv.setTypeface(AndroidUtilities.bold());
        valTv.setTextColor(barColor);
        header.addView(valTv);

        FrameLayout track = new FrameLayout(root.getContext());
        track.setBackground(Theme.createRoundRectDrawable(dp(4), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        root.addView(track, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 8, 0, 0, 0, 8));

        final View fill = new View(root.getContext());
        fill.setBackground(Theme.createRoundRectDrawable(dp(4), barColor));
        track.addView(fill, LayoutHelper.createFrame(0, LayoutHelper.MATCH_PARENT, Gravity.LEFT));
        final float clamped = Math.max(0.03f, Math.min(1f, fraction));
        track.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            if (w > 0) {
                int targetW = Math.max(dp(6), Math.round(w * clamped));
                if (fill.getLayoutParams().width != targetW) {
                    fill.getLayoutParams().width = targetW;
                    fill.requestLayout();
                }
            }
        });
    }

    private interface CardBinder {
        void bind(LinearLayout root, Theme.ResourcesProvider rp);
        String key();
    }

    private static final class CardFactory extends UItem.UItemFactory<LinearLayout> {
        static {
            setup(new CardFactory());
        }

        @Override
        public LinearLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            LinearLayout layout = new LinearLayout(context);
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
            UItem item = UItem.ofFactory(CardFactory.class);
            item.id = id;
            item.object = binder;
            return item;
        }
    }
}
