package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.IntroActivity;
import org.telegram.ui.PremiumPreviewFragment;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.premium.EvePremiumRepository;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Mission 6 regression tests covering Student Study Hub JSON parsers,
 * fragment lifecycle & SimpleGlass chrome contract, streak/daily goal math,
 * bookmark personal notes, bilingual question detection,
 * Rank/Percentile & topper gap prediction, and Premium expiry reminder gating.
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        manifest = Config.NONE,
        application = Application.class,
        shadows = {
                EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
                EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
                EveAdminLeaderboardThemeTest.ShadowLocalization.class,
                EveAdminLeaderboardThemeTest.ShadowLocationController.class
        }
)
public class EveStudentStudyHubMission6Test {

    @After
    public void tearDown() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Before
    public void setUp() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }

                @Override
                protected ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new ILocationServiceProvider() {
                        @Override public void init(Context context) {}
                        @Override public ILocationRequest onCreateLocationRequest() {
                            return new ILocationRequest() {
                                @Override public void setPriority(int priority) {}
                                @Override public void setInterval(long interval) {}
                                @Override public void setFastestInterval(long interval) {}
                            };
                        }
                        @Override public IMapApiClient onCreateLocationServicesAPI(
                                Context context,
                                IAPIConnectionCallbacks connectionCallbacks,
                                IAPIOnConnectionFailedListener failedListener) {
                            return new IMapApiClient() {
                                @Override public void connect() {}
                                @Override public void disconnect() {}
                            };
                        }
                        @Override public boolean checkServices() { return false; }
                        @Override public void getLastLocation(Consumer<Location> callback) {}
                        @Override public void requestLocationUpdates(ILocationRequest request, ILocationListener locationListener) {}
                        @Override public void removeLocationUpdates(ILocationListener locationListener) {}
                        @Override public void checkLocationSettings(ILocationRequest request, Consumer<Integer> callback) {}
                    };
                }
            };
        }
    }

    @Test
    public void studyHubFragment_lifecycleCreateFillDestroy_enforcesSimpleGlassAndOmitsVirtualRooms() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveStudyHubFragment fragment = new EveStudyHubFragment();

        Method useSimpleActionBar = EveStudyHubFragment.class.getDeclaredMethod("useSimpleActionBar");
        useSimpleActionBar.setAccessible(true);
        assertTrue((Boolean) useSimpleActionBar.invoke(fragment));

        Method useFade = EveStudyHubFragment.class.getDeclaredMethod("useFadeDrawableForActionBar");
        useFade.setAccessible(true);
        assertFalse((Boolean) useFade.invoke(fragment));

        assertTrue(fragment.isSupportEdgeToEdge());
        assertFalse(fragment.drawEdgeNavigationBar());
        assertTrue(fragment.onFragmentCreate());

        SimpleActionBar bar = fragment.createSimpleActionBar(context);
        assertNotNull(bar);

        View root = fragment.createView(context);
        assertNotNull(root);

        Method getList = EveStudyHubFragment.class.getDeclaredMethod("getListViewForSimpleGlass");
        getList.setAccessible(true);
        assertNotNull(getList.invoke(fragment));

        // Verify fillItems with empty/null state and with populated summary + bookmarks
        Method fillItems = EveStudyHubFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillItems.setAccessible(true);

        ArrayList<UItem> emptyItems = new ArrayList<>();
        fillItems.invoke(fragment, emptyItems, null);
        assertFalse(emptyItems.isEmpty());

        Field summaryField = EveStudyHubFragment.class.getDeclaredField("summary");
        summaryField.setAccessible(true);
        summaryField.set(fragment, new EveExamModels.StudyHubSummary(
                3, 5, "2026-12-03", "2026-12-03", 1, 10, 20, 1733210000000L, 1,
                Collections.singletonList(new EveExamModels.StudyTopicStat("Polity", 10, 8, 2, 6, 25)),
                Collections.singletonList(new EveExamModels.StudyWrongQuestion(
                        "q-1", "Fundamental Rights?", "",
                        "Part I", "Part II", "Part III", "Part IV", "", "", "", "",
                        "B", "Part II", "", "C", "Part III", "",
                        "Part III.", "", "Polity", "ssc", "SSC CGL", 1733210000000L, false, 0, ""))));

        Field bookmarksField = EveStudyHubFragment.class.getDeclaredField("bookmarks");
        bookmarksField.setAccessible(true);
        bookmarksField.set(fragment, Collections.singletonList(
                new EveExamModels.BookmarkedQuestion(
                        "q-b1", "upsc", "UPSC", 1, "Capital of India?", "", "A", "B", "C", "D",
                        "", "", "", "", "A", "New Delhi", "", "Geography", false, 0, "",
                        1733210000000L, "Revise GK", 1733210000000L)));

        // Verify Mistake Notebook tab (default tab 0) renders header
        ArrayList<UItem> mistakeTabItems = new ArrayList<>();
        fillItems.invoke(fragment, mistakeTabItems, null);
        boolean hasMistakeHeader = false;
        for (UItem item : mistakeTabItems) {
            if (item != null && item.text != null && item.text.toString().contains("Mistake Notebook")) {
                hasMistakeHeader = true;
            }
        }
        assertTrue(hasMistakeHeader);

        // Switch to Bookmarks tab (tab 1) and verify all existing Study Hub sections stay intact
        Field tabField = EveStudyHubFragment.class.getDeclaredField("currentTab");
        tabField.setAccessible(true);
        tabField.setInt(fragment, 1);

        ArrayList<UItem> populatedItems = new ArrayList<>();
        fillItems.invoke(fragment, populatedItems, null);

        boolean hasStreakHeader = false;
        boolean hasWeakTopicsHeader = false;
        boolean hasWrongHeader = false;
        boolean hasBookmarksHeader = false;
        boolean hasRoomsHeader = false;
        for (UItem item : populatedItems) {
            if (item != null && item.text != null) {
                String txt = item.text.toString();
                if (txt.contains("Daily Study Streak")) hasStreakHeader = true;
                if (txt.contains("Weak Topics")) hasWeakTopicsHeader = true;
                if (txt.contains("Wrong-Answer Revision")) hasWrongHeader = true;
                if (txt.contains("Bookmarks & Personal Notes")) hasBookmarksHeader = true;
                if (txt.contains("Study Groups & Channels")) hasRoomsHeader = true;
            }
        }
        assertTrue(hasStreakHeader);
        assertTrue(hasWeakTopicsHeader);
        assertTrue(hasWrongHeader);
        assertTrue(hasBookmarksHeader);
        assertFalse("Study Groups & Channels section must stay removed", hasRoomsHeader);

        // Exercise null-safe onClick without ParentLayout
        Method onClick = EveStudyHubFragment.class.getDeclaredMethod("onClick", UItem.class, View.class, int.class, float.class, float.class);
        onClick.setAccessible(true);
        onClick.invoke(fragment, null, null, 0, 0f, 0f);
        onClick.invoke(fragment, UItem.asHeader("noop"), null, 0, 0f, 0f);

        fragment.onFragmentDestroy();
    }

    @Test
    public void introActivity_neverShowsHindiContinueSwitchText() throws Exception {
        IntroActivity intro = new IntroActivity();
        Field tvField = IntroActivity.class.getDeclaredField("switchLanguageTextView");
        tvField.setAccessible(true);
        TextView tv = new TextView(ApplicationProvider.getApplicationContext());
        tv.setText("हिन्दी में जारी रखें");
        tv.setVisibility(View.VISIBLE);
        tvField.set(intro, tv);

        Method checkContinue = IntroActivity.class.getDeclaredMethod("checkContinueText");
        checkContinue.setAccessible(true);
        checkContinue.invoke(intro);

        assertEquals(View.GONE, tv.getVisibility());
        assertEquals("", tv.getText().toString());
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
