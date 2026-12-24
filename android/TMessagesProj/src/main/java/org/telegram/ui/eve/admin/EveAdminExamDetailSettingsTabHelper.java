package org.telegram.ui.eve.admin;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure structural builder for the Leaf Exam {@code Settings} tab in {@link EveAdminExamDetailFragment}.
 */
final class EveAdminExamDetailSettingsTabHelper {

    private EveAdminExamDetailSettingsTabHelper() {
    }

    static void fill(
            @NonNull ArrayList<UItem> items,
            @NonNull EveAdminModels.AdminExamItem exam,
            @NonNull List<EveAdminModels.AdminGeneratedTestItem> allTests,
            @Nullable EveAdminModels.ExamHealthSummary healthSummary,
            @Nullable EveAdminModels.QuestionFreshnessSummary freshnessSummary,
            boolean canManageExams,
            boolean canExamInsights,
            boolean canExamHealth,
            boolean canFreshness) {
        if (canManageExams) {
            items.add(UItem.asHeader("Rules & AI Generation"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_EDIT_SETTINGS,
                    IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.filled_profile_settings,
                    "Exam Settings",
                    EveAdminExamDetailFragment.buildExamSettingsSummary(exam),
                    "Edit"));
            boolean hasPrompt = !TextUtils.isEmpty(exam.aiPrompt) || !TextUtils.isEmpty(exam.generationPrompt);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_GENERATE_TEST,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_bot,
                    "AI Generation",
                    EveAdminExamDetailFragment.buildAiGenerationSummary(exam),
                    hasPrompt ? "Edit" : "Setup"));
            items.add(UItem.asShadow(null));
        }

        ArrayList<UItem> insightsRows = new ArrayList<>();
        if (canExamInsights) {
            insightsRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_EXAM_INSIGHTS,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.eve_ic_fluent_overview,
                    "Exam Insights",
                    "Attempts, weak topics & question quality",
                    null));
        }
        if (canExamHealth) {
            int covPct = healthSummary != null ? healthSummary.topicCoveragePct : 0;
            String healthBadge = healthSummary != null ? (covPct + "% covered") : "Details";
            insightsRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_HEALTH_CARD,
                    covPct >= 75 ? IconBackgroundColors.GREEN.top : IconBackgroundColors.ORANGE.top,
                    covPct >= 75 ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.ORANGE.bottom,
                    R.drawable.eve_ic_fluent_info,
                    "Exam Health",
                    EveAdminExamDetailFragment.formatHealthCardLine(exam, healthSummary, allTests, System.currentTimeMillis()),
                    healthBadge));
        }
        if (canFreshness) {
            insightsRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_QUESTION_FRESHNESS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.eve_ic_fluent_history,
                    "Question Freshness",
                    freshnessSummary != null
                            ? EveAdminQuestionFreshnessFragment.formatFreshnessHeadline(freshnessSummary)
                            : "Uniqueness % & near-duplicate scanner",
                    freshnessSummary != null && freshnessSummary.totalQuestions > 0
                            ? (Math.round(freshnessSummary.uniquenessPct) + "%")
                            : "Scan"));
        }
        if (!insightsRows.isEmpty()) {
            items.add(UItem.asHeader("Insights & Quality"));
            items.addAll(insightsRows);
            items.add(UItem.asShadow(null));
        }

        if (canManageExams) {
            boolean hasLbOverride = exam.leaderboardTheme != null && exam.leaderboardTheme.hasCustomIcons();
            items.add(UItem.asHeader("Appearance"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_LEADERBOARD_APPEARANCE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.filled_card_color,
                    "Leaderboard Appearance",
                    hasLbOverride ? "Custom podium icons active for this exam" : "Inheriting global leaderboard appearance",
                    hasLbOverride ? "Custom" : "Global"));
            items.add(UItem.asShadow("Tap the exam DP header above to change photo, animated emoji, or playback mode."));
        }
    }
}
