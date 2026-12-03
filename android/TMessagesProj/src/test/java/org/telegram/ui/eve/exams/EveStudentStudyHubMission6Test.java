package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.PremiumPreviewFragment;
import org.telegram.ui.eve.premium.EvePremiumRepository;

import java.util.Collections;
import java.util.List;

/**
 * Mission 6 regression tests covering Student Study Hub JSON parsers,
 * streak/daily goal math, bookmark personal notes, bilingual question detection,
 * Rank/Percentile & topper gap prediction, and Premium expiry reminder gating.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveStudentStudyHubMission6Test {

    @Before
    public void setUp() {
        ApplicationLoader.applicationContext = ApplicationProvider.getApplicationContext();
    }

    @Test
    public void studyHubSummaryParser_mapsStreakGoalWeakTopicsAndWrongRevisionQueue() throws Exception {
        assertNotNull(EveStudyHubFragment.class);

        JSONObject root = new JSONObject()
                .put("dailyStreak", 4)
                .put("longestStreak", 9)
                .put("lastActiveDate", "2026-12-03")
                .put("todayDate", "2026-12-03")
                .put("todayAttemptCount", 2)
                .put("todayQuestionsAnswered", 30)
                .put("dailyQuestionGoal", 50)
                .put("goalUpdatedAt", 1733210000000L)
                .put("bookmarksCount", 6)
                .put("weakTopics", new JSONArray()
                        .put(new JSONObject()
                                .put("topic", "Polity")
                                .put("totalCount", 10)
                                .put("attemptedCount", 8)
                                .put("correctCount", 2)
                                .put("wrongCount", 6)
                                .put("accuracyPercent", 25)))
                .put("wrongRevisionQueue", new JSONArray()
                        .put(new JSONObject()
                                .put("questionId", "q-1")
                                .put("questionText", "Fundamental Rights are in which Part?")
                                .put("questionTextHi", "मौलिक अधिकार किस भाग में हैं?")
                                .put("selected", "B")
                                .put("selectedText", "Part II")
                                .put("correct", "C")
                                .put("correctText", "Part III")
                                .put("explanation", "Part III (Articles 12-35).")
                                .put("explanationHi", "भाग III (अनुच्छेद 12-35)।")
                                .put("topic", "Polity")
                                .put("examId", "ssc")
                                .put("examName", "SSC CGL")
                                .put("timestamp", 1733210000000L)
                                .put("isPyq", true)
                                .put("pyqYear", 2023)
                                .put("pyqPaper", "Tier 1")));

        EveExamModels.StudyHubSummary summary = EveExamRepository.parseStudyHubSummary(root);
        assertEquals(4, summary.dailyStreak);
        assertEquals(9, summary.longestStreak);
        assertEquals(30, summary.todayQuestionsAnswered);
        assertEquals(50, summary.dailyQuestionGoal);
        assertEquals(60, summary.goalProgressPercent());
        assertEquals(1, summary.weakTopics.size());
        assertEquals("Polity", summary.weakTopics.get(0).topic);
        assertEquals(25, summary.weakTopics.get(0).accuracyPercent);

        assertEquals(1, summary.wrongRevisionQueue.size());
        EveExamModels.StudyWrongQuestion wrong = summary.wrongRevisionQueue.get(0);
        assertTrue(wrong.hasHindiVariant());
        assertEquals("Fundamental Rights are in which Part?", wrong.getLocalizedQuestion(false));
        assertEquals("मौलिक अधिकार किस भाग में हैं?", wrong.getLocalizedQuestion(true));
        assertEquals("भाग III (अनुच्छेद 12-35)।", wrong.getLocalizedExplanation(true));

        EveExamModels.StudyHubSummary updated = summary.withDailyGoal(60);
        assertEquals(60, updated.dailyQuestionGoal);
        assertEquals(50, updated.goalProgressPercent());
    }

    @Test
    public void bookmarksParser_mapsPersonalNoteAndImmutableUpdate() throws Exception {
        JSONArray arr = new JSONArray()
                .put(new JSONObject()
                        .put("questionId", "q-b1")
                        .put("examId", "upsc")
                        .put("examName", "UPSC Prelims")
                        .put("questionNumber", 7)
                        .put("questionText", "Capital of India?")
                        .put("correctAnswer", "A")
                        .put("explanation", "New Delhi")
                        .put("topic", "Geography")
                        .put("personalNote", "Revise static GK list")
                        .put("noteUpdatedAt", 1733210000000L));

        List<EveExamModels.BookmarkedQuestion> list = EveExamRepository.parseBookmarkedQuestions(arr);
        assertEquals(1, list.size());
        EveExamModels.BookmarkedQuestion item = list.get(0);
        assertEquals("q-b1", item.questionId);
        assertEquals("Revise static GK list", item.personalNote);
        assertFalse(item.hasHindiVariant());

        EveExamModels.BookmarkedQuestion edited = item.withPersonalNote("Updated note", 1733220000000L);
        assertEquals("Updated note", edited.personalNote);
        assertEquals(1733220000000L, edited.noteUpdatedAt);
    }

    @Test
    public void bilingualDetection_handlesHindiQuestionOrOptionsAndExplanation() {
        EveExamModels.TestQuestion optionsOnlyHi = new EveExamModels.TestQuestion(
                "q-opt", "ex-1", 1, "Select the unit", "",
                "Meter", "Volt", "Watt", "Joule",
                "मीटर", "", "", "",
                "Physics");
        assertTrue(optionsOnlyHi.hasHindiVariant());
        assertEquals("मीटर", optionsOnlyHi.getOptionText("A", true));
        assertEquals("Meter", optionsOnlyHi.getOptionText("A", false));

        EveExamModels.AttemptAnswerReview ansReview = new EveExamModels.AttemptAnswerReview(
                "q-rev", 1, "Q", "", "A", "OptA", "", "B", "OptB", "",
                "Because EN", "क्योंकि हिंदी", "Science", false, 12);
        assertTrue(ansReview.hasHindiVariant());
        assertEquals("क्योंकि हिंदी", ansReview.getLocalizedExplanation(true));
    }

    @Test
    public void rankPredictionFormatting_omitsOfflineOrUnder2ParticipantsAndComputesGap() {
        assertNull(EveTestResultFragment.buildRankPredictionTitle(null));

        EveExamModels.LeaderboardStats singleParticipant = new EveExamModels.LeaderboardStats(
                1, 80.0, 80.0, 1, 80.0, 60, 100.0);
        assertNull(EveTestResultFragment.buildRankPredictionTitle(singleParticipant));

        EveExamModels.LeaderboardStats liveStats = new EveExamModels.LeaderboardStats(
                50, 92.5, 64.0, 4, 80.0, 180, 93.9);
        String title = EveTestResultFragment.buildRankPredictionTitle(liveStats);
        assertNotNull(title);
        assertTrue(title.contains("#4 / 50"));
        assertTrue(title.contains("93.9%ile"));

        String sub = EveTestResultFragment.buildRankPredictionSubtitle(liveStats, 80.0);
        assertTrue(sub.contains("12.50 behind Topper (92.50)"));
        assertTrue(sub.contains("Avg: 64"));
    }

    @Test
    public void premiumExpiryBanner_triggersOnlyWithinSevenDaysNonLifetime() {
        long nowMs = 1_700_000_000_000L;
        long oneDayMs = 86_400_000L;
        EvePremiumRepository.PlanDetails plan = new EvePremiumRepository.PlanDetails(
                true, "pro", "EVE Premium", 99, "INR", 30, false, "", Collections.emptyList(), false, false, 10);

        EvePremiumRepository.EntitlementStatus threeDaysLeft = new EvePremiumRepository.EntitlementStatus(
                true, "ACTIVE", "EVE Premium", 1_690_000_000_000L, nowMs + 3 * oneDayMs, false, "upi");
        String msg3 = PremiumPreviewFragment.buildEveExpiryReminderText(
                new EvePremiumRepository.PremiumSnapshot(plan, threeDaysLeft), nowMs);
        assertNotNull(msg3);
        assertTrue(msg3.contains("3 days"));

        EvePremiumRepository.EntitlementStatus tenDaysLeft = new EvePremiumRepository.EntitlementStatus(
                true, "ACTIVE", "EVE Premium", 1_690_000_000_000L, nowMs + 10 * oneDayMs, false, "upi");
        assertNull(PremiumPreviewFragment.buildEveExpiryReminderText(
                new EvePremiumRepository.PremiumSnapshot(plan, tenDaysLeft), nowMs));

        EvePremiumRepository.EntitlementStatus lifetime = new EvePremiumRepository.EntitlementStatus(
                true, "ACTIVE", "EVE Lifetime", 1_690_000_000_000L, nowMs + 2 * oneDayMs, true, "admin");
        assertNull(PremiumPreviewFragment.buildEveExpiryReminderText(
                new EvePremiumRepository.PremiumSnapshot(plan, lifetime), nowMs));
    }
}
