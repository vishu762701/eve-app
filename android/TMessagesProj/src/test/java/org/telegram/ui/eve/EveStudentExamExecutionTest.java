package org.telegram.ui.eve;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.PushListenerController;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.storage.EveStorage;
import org.telegram.ui.eve.exams.EveExamChatRowCell;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;
import org.telegram.ui.eve.exams.EveExamTestsFragment;
import org.telegram.ui.eve.exams.EveHomeBannerCarouselView;
import org.telegram.ui.eve.exams.EveLeaderboardFragment;
import org.telegram.ui.eve.exams.EveResultDetailFragment;
import org.telegram.ui.eve.exams.EveResultHistoryFragment;
import org.telegram.ui.eve.exams.EveTestPlayerFragment;
import org.telegram.ui.eve.exams.EveTestResultFragment;
import org.telegram.ui.eve.notifications.EveNotificationHelper;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies interactive student exam execution contracts (start, bilingual questions,
 * server-authoritative grading/review, history, leaderboard) and strict isolation
 * between Telegram chat push notifications and EVE FCM exam notifications.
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
public class EveStudentExamExecutionTest {

    @Before
    public void setUpAppContext() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override protected String onGetApplicationId() { return "com.eve.app"; }
                @Override protected ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new ILocationServiceProvider() {
                        @Override public void init(Context context) {}
                        @Override public ILocationRequest onCreateLocationRequest() {
                            return new ILocationRequest() {
                                @Override public void setPriority(int priority) {}
                                @Override public void setInterval(long interval) {}
                                @Override public void setFastestInterval(long interval) {}
                            };
                        }
                        @Override public IMapApiClient onCreateLocationServicesAPI(Context c, IAPIConnectionCallbacks a, IAPIOnConnectionFailedListener b) {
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
    public void startAttemptAndBilingualQuestions_parseServerPayload() throws Exception {
        String key = EveExamModels.buildAttemptKey("exam-ssc", "test-01");
        assertEquals("exam-ssc__test-01", key);

        JSONObject startData = new JSONObject("{"
                + "\"alreadySubmitted\":false,"
                + "\"clientAttemptId\":\"sess-uuid-1\","
                + "\"startedAt\":1700000000000,"
                + "\"timeLimitSeconds\":1800,"
                + "\"remainingSeconds\":1500,"
                + "\"questions\":[{"
                + "  \"id\":\"test-01_0\","
                + "  \"examId\":\"exam-ssc\","
                + "  \"questionText\":\"Capital of India?\","
                + "  \"questionTextHi\":\"भारत की राजधानी क्या है?\","
                + "  \"optionA\":\"Mumbai\",\"optionB\":\"New Delhi\",\"optionC\":\"Kolkata\",\"optionD\":\"Chennai\","
                + "  \"optionAHi\":\"मुंबई\",\"optionBHi\":\"नई दिल्ली\",\"optionCHi\":\"कोलकाता\",\"optionDHi\":\"चेन्नई\","
                + "  \"topic\":\"Polity\""
                + "}]}");

        EveExamModels.StartAttemptResult start = EveExamRepository.parseStartAttemptResult(startData, "exam-ssc");
        assertFalse(start.alreadySubmitted);
        assertEquals("sess-uuid-1", start.clientAttemptId);
        assertEquals(1800, start.timeLimitSeconds);
        assertEquals(1500, start.remainingSeconds);
        assertEquals(1, start.questions.size());

        EveExamModels.TestQuestion q = start.questions.get(0);
        assertTrue(q.hasHindiVariant());
        assertEquals("Capital of India?", q.getQuestionText(false));
        assertEquals("भारत की राजधानी क्या है?", q.getQuestionText(true));
        assertEquals("New Delhi", q.getOptionText("B", false));
        assertEquals("नई दिल्ली", q.getOptionText("B", true));
    }

    @Test
    public void attemptResultHistoryAndLeaderboard_parseServerGradingAndStats() throws Exception {
        JSONObject submitData = new JSONObject("{"
                + "\"attemptId\":\"att-1\","
                + "\"score\":3.75,"
                + "\"total\":5,"
                + "\"correct\":4,"
                + "\"wrong\":1,"
                + "\"unattempted\":0,"
                + "\"timeTakenSeconds\":140,"
                + "\"counted\":1,"
                + "\"answers\":[{"
                + "  \"questionId\":\"q1\",\"number\":1,"
                + "  \"questionText\":\"2+2?\",\"questionTextHi\":\"2+2?\","
                + "  \"selected\":\"B\",\"selectedText\":\"4\",\"correct\":\"B\",\"correctText\":\"4\","
                + "  \"explanation\":\"2+2 equals 4\",\"explanationHi\":\"2+2 बराबर 4\","
                + "  \"topic\":\"Quant\",\"isBookmarked\":true,\"timeTakenSeconds\":15"
                + "}]}");

        EveExamModels.AttemptResult result = EveExamRepository.parseAttemptResult(
                submitData, "ex__t1", "SSC Mock", "SSC", "Ravi");
        assertNotNull(result);
        assertEquals("att-1", result.attemptId);
        assertEquals(3.75, result.score, 0.001);
        assertEquals(80, result.getAccuracyPercent());
        assertEquals(1, result.answers.size());
        assertTrue(result.answers.get(0).isCorrect());
        assertTrue(result.answers.get(0).isBookmarked);

        JSONArray lbArr = new JSONArray("[{\"userId\":\"u1\",\"displayName\":\"Ravi\",\"score\":92.5,\"total\":100,\"accuracy\":94,\"timeTakenSeconds\":420}]");
        List<EveExamModels.LeaderboardEntry> entries = EveExamRepository.parseLeaderboardEntries(lbArr);
        assertEquals(1, entries.size());
        assertEquals("Ravi", entries.get(0).displayName);
        assertEquals(92.5, entries.get(0).score, 0.001);

        JSONObject statsJson = new JSONObject("{\"participants\":50,\"topperScore\":98.0,\"averageScore\":71.4,\"myRank\":3,\"myScore\":92.5,\"myTimeSeconds\":420,\"myPercentile\":95.9}");
        EveExamModels.LeaderboardStats stats = EveExamRepository.parseLeaderboardStats(statsJson);
        assertNotNull(stats);
        assertEquals(Integer.valueOf(3), stats.myRank);
        assertEquals(95.9, stats.myPercentile, 0.001);

        assertNotNull(EveTestPlayerFragment.class);
        assertNotNull(EveTestResultFragment.class);
        assertNotNull(EveResultHistoryFragment.class);
        assertNotNull(EveLeaderboardFragment.class);
    }

    @Test
    public void notificationIsolation_blocksTelegramPushAndAllowsEveExamPush() {
        assertTrue(PushListenerController.EVE_DISABLE_TELEGRAM_PUSH);

        Map<String, String> tgData = new HashMap<>();
        tgData.put("p", "encrypted-telegram-payload");
        assertTrue(EveNotificationHelper.isTelegramPushPayload(tgData));

        Map<String, String> eveData = new HashMap<>();
        eveData.put("eve_type", "NEW_TEST");
        eveData.put("title", "New SSC Mock Live");
        eveData.put("body", "Attempt Mock 4 now");
        assertFalse(EveNotificationHelper.isTelegramPushPayload(eveData));
    }

    @Test
    public void reportDialogReasonSelector_defaultsToFirstAndTracksSingleChoiceSelection() {
        assertEquals(
                java.util.Arrays.asList(
                        "Wrong Answer Key",
                        "Wrong or Unclear Question",
                        "Wrong Translation (EN / HI)",
                        "Wrong or Missing Solution",
                        "Out of Syllabus",
                        "Typo / Formatting Issue",
                        "Other"
                ),
                java.util.Arrays.asList(EveTestResultFragment.REPORT_REASONS)
        );
        int[] pickedIdx = new int[] { -1 };
        LinearLayout group = EveTestResultFragment.buildReportReasonGroup(
                ApplicationProvider.getApplicationContext(),
                EveTestResultFragment.REPORT_REASONS,
                pickedIdx,
                null
        );
        assertEquals(EveTestResultFragment.REPORT_REASONS.length, group.getChildCount());
        assertEquals(0, pickedIdx[0]);
        org.telegram.ui.Cells.RadioColorCell firstCell = (org.telegram.ui.Cells.RadioColorCell) group.getChildAt(0);
        org.telegram.ui.Cells.RadioColorCell thirdCell = (org.telegram.ui.Cells.RadioColorCell) group.getChildAt(2);
        assertTrue(firstCell.isChecked());
        assertFalse(thirdCell.isChecked());

        thirdCell.performClick();
        assertEquals(2, pickedIdx[0]);
        assertEquals("Wrong Translation (EN / HI)", EveTestResultFragment.REPORT_REASONS[pickedIdx[0]]);
        assertFalse(firstCell.isChecked());
        assertTrue(thirdCell.isChecked());
    }

    @Test
    public void studentPollModel_tracksVotesCountsAndUiScreensExist() throws Exception {
        Map<Integer, Integer> counts = new HashMap<>();
        counts.put(0, 3);
        counts.put(1, 7);
        org.telegram.ui.eve.polls.EvePollModel model = new org.telegram.ui.eve.polls.EvePollModel(
                "poll-1",
                "Preferred Mock Timing?",
                java.util.Arrays.asList("Morning", "Evening"),
                counts,
                10,
                true,
                1700000000000L,
                0L,
                "owner@example.com",
                null
        );
        assertEquals(10, model.totalVotes);
        assertEquals(7, model.getWinningVotes());
        assertEquals(3, model.getOptionVotes(0));

        org.telegram.ui.eve.polls.EvePollModel voted = model.withRecordedVote(0);
        assertEquals(Integer.valueOf(0), voted.myVoteIndex);
        assertEquals(11, voted.totalVotes);
        assertEquals(4, voted.getOptionVotes(0));

        // Double vote on same immutable model snapshot is a no-op
        org.telegram.ui.eve.polls.EvePollModel secondVote = voted.withRecordedVote(1);
        assertEquals(Integer.valueOf(0), secondVote.myVoteIndex);
        assertEquals(11, secondVote.totalVotes);

        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EveExamTestsFragment"));

        org.telegram.ui.eve.exams.EveLeaderboardFragment studentLb =
                new org.telegram.ui.eve.exams.EveLeaderboardFragment("", "Leaderboard", true);
        assertFalse(studentLb.isAdminInspectionMode());

        // Ascending natural mock test ordering
        java.util.List<org.telegram.ui.eve.exams.EveExamModels.GeneratedTestSummary> unordered = new java.util.ArrayList<>();
        unordered.add(new org.telegram.ui.eve.exams.EveExamModels.GeneratedTestSummary("g10", "ex", "SSC", "Test 10", "Test 10", 5000L, "live", 20, 0L));
        unordered.add(new org.telegram.ui.eve.exams.EveExamModels.GeneratedTestSummary("g2", "ex", "SSC", "Test 2", "Test 2", 2000L, "live", 20, 0L));
        unordered.add(new org.telegram.ui.eve.exams.EveExamModels.GeneratedTestSummary("g1", "ex", "SSC", "Test 1", "Test 1", 1000L, "live", 20, 0L));
        unordered.add(new org.telegram.ui.eve.exams.EveExamModels.GeneratedTestSummary("g4", "ex", "SSC", "Mock 4", "Mock 4", 4000L, "live", 20, 0L));
        unordered.add(new org.telegram.ui.eve.exams.EveExamModels.GeneratedTestSummary("g3", "ex", "SSC", "Mock 3", "Mock 3", 3000L, "live", 20, 0L));
        java.util.Collections.sort(unordered, org.telegram.ui.eve.exams.EveExamTestsFragment.NATURAL_TEST_COMPARATOR);
        assertEquals("Test 1", unordered.get(0).testNumber);
        assertEquals("Test 2", unordered.get(1).testNumber);
        assertEquals("Mock 3", unordered.get(2).testNumber);
        assertEquals("Mock 4", unordered.get(3).testNumber);
        assertEquals("Test 10", unordered.get(4).testNumber);

        // ExamSummary -> CustomDialog carries avatar metadata & resolves relative URLs
        org.telegram.ui.eve.exams.EveExamModels.ExamSummary examWithAvatar =
                new org.telegram.ui.eve.exams.EveExamModels.ExamSummary(
                        "ex-av", "UPSC Prelims", 120, "UPSC", 100, "Test 1", "1/3",
                        "", "live", 0L, 4, "Test 1", 0, true,
                        "/api/exams/ex-av/avatar?v=1", "🏛️", 4);
        org.telegram.ui.Cells.DialogCell.CustomDialog dialog =
                org.telegram.ui.eve.exams.EveExamDialogsMapper.toCustomDialog(examWithAvatar);
        assertEquals("/api/exams/ex-av/avatar?v=1", dialog.avatarUrl);
        assertEquals("🏛️", dialog.avatarEmoji);
        assertEquals(4, dialog.avatarColor);
        assertEquals(
                "https://eve-backend.anyqueairdrop.workers.dev/api/exams/ex-av/avatar?v=1",
                org.telegram.ui.eve.auth.EveBackendClient.resolveMediaUrl(dialog.avatarUrl)
        );

        // Compact sleek Home banner carousel height = 120dp
        assertEquals(
                org.telegram.messenger.AndroidUtilities.dp(120),
                org.telegram.ui.eve.exams.EveHomeBannerCarouselView.computeBannerHeightPx()
        );

        // parseAllExamsCatalog preserves sub-exams while parseExamCatalog keeps top-level exams for Home
        org.json.JSONArray catalogArr = new org.json.JSONArray("["
                + "{\"id\":\"parent-1\",\"examName\":\"SSC CGL\",\"publishMode\":\"live\"},"
                + "{\"id\":\"sub-1\",\"examName\":\"Maths Tier 1\",\"parentExamId\":\"parent-1\",\"publishMode\":\"live\",\"avatarEmoji\":\"📘\",\"avatarColor\":1}"
                + "]");
        java.util.List<org.telegram.ui.eve.exams.EveExamModels.ExamSummary> topLevel =
                org.telegram.ui.eve.exams.EveExamRepository.parseExamCatalog(catalogArr, null);
        java.util.List<org.telegram.ui.eve.exams.EveExamModels.ExamSummary> allItems =
                org.telegram.ui.eve.exams.EveExamRepository.parseAllExamsCatalog(catalogArr, null, java.util.Collections.emptySet());
        assertEquals(1, topLevel.size());
        assertEquals("parent-1", topLevel.get(0).id);
        assertEquals(2, allItems.size());
    }

    @Test
    public void testPlayerStartupGuards_paletteTimerStatesAndCutoffEvaluation() throws Exception {
        // 1. Startup guards against null/empty/malformed payloads
        assertFalse(EveTestPlayerFragment.validateStartupSession("", null, "").isEmpty());
        assertFalse(EveTestPlayerFragment.validateStartupSession("k1", null, "Network down").isEmpty());
        assertEquals("Network down", EveTestPlayerFragment.validateStartupSession("k1", null, "Network down"));
        assertFalse(EveTestPlayerFragment.validateStartupSession("k1", null, "").isEmpty());

        EveExamModels.StartAttemptResult emptyQs = new EveExamModels.StartAttemptResult(
                false, "", "c-1", 1000L, 1800, 1800, java.util.Collections.emptyList());
        assertEquals("No questions are available in this test yet.",
                EveTestPlayerFragment.validateStartupSession("k1", emptyQs, ""));

        EveExamModels.StartAttemptResult submittedNoId = new EveExamModels.StartAttemptResult(
                true, "", "c-1", 1000L, 1800, 1800, java.util.Collections.emptyList());
        assertFalse(EveTestPlayerFragment.validateStartupSession("k1", submittedNoId, "").isEmpty());

        EveExamModels.StartAttemptResult submittedValid = new EveExamModels.StartAttemptResult(
                true, "att-99", "c-1", 1000L, 1800, 1800, java.util.Collections.emptyList());
        assertEquals("ALREADY_SUBMITTED", EveTestPlayerFragment.validateStartupSession("k1", submittedValid, ""));

        java.util.List<EveExamModels.TestQuestion> validList = java.util.Collections.singletonList(
                new EveExamModels.TestQuestion("q1", "ex1", 1, "Q?", "", "A", "B", "C", "D", "", "", "", "", "GS"));
        EveExamModels.StartAttemptResult validStart = new EveExamModels.StartAttemptResult(
                false, "", "c-1", 1000L, 1800, 1800, validList);
        assertEquals("", EveTestPlayerFragment.validateStartupSession("k1", validStart, ""));

        // 2. All 4 Palette states & Low-time red warning (<= 120s)
        assertEquals(EveTestPlayerFragment.PaletteState.UNVISITED, EveTestPlayerFragment.resolvePaletteState(false, false));
        assertEquals(EveTestPlayerFragment.PaletteState.ANSWERED, EveTestPlayerFragment.resolvePaletteState(true, false));
        assertEquals(EveTestPlayerFragment.PaletteState.MARKED, EveTestPlayerFragment.resolvePaletteState(false, true));
        assertEquals(EveTestPlayerFragment.PaletteState.ANSWERED_AND_MARKED, EveTestPlayerFragment.resolvePaletteState(true, true));
        assertTrue(EveTestPlayerFragment.isLowTimeWarning(120, 1800));
        assertFalse(EveTestPlayerFragment.isLowTimeWarning(121, 1800));
        assertFalse(EveTestPlayerFragment.isLowTimeWarning(0, 0));

        // 3. ExamSummary cutoffs & syllabus parsing + Cutoff badge evaluation
        JSONArray cutCatalog = new JSONArray("[{"
                + "\"id\":\"ex-cut\",\"examName\":\"UPSC Prelims\",\"publishMode\":\"live\","
                + "\"syllabusUrl\":\"/api/exams/ex-cut/syllabus?k=tg%3A101%3ABQAC_upsc&v=1700000000000\",\"syllabusFileName\":\"upsc.pdf\","
                + "\"cutoffs\":{\"General\":105,\"OBC\":98.5,\"SC\":88,\"ST\":82,\"EWS\":100}"
                + "}]");
        List<EveExamModels.ExamSummary> parsedCatalog = EveExamRepository.parseExamCatalog(cutCatalog, null);
        assertEquals(1, parsedCatalog.size());
        EveExamModels.ExamSummary cutExam = parsedCatalog.get(0);
        assertTrue(cutExam.hasSyllabus());
        assertEquals(Double.valueOf(98.5), cutExam.getCutoffForCategory("OBC"));

        EveTestResultFragment.CutoffEvaluation cleared = EveTestResultFragment.evaluateCutoffStatus(104.0, "OBC", cutExam.getCutoffForCategory("OBC"));
        assertTrue(cleared.hasCutoff);
        assertTrue(cleared.cleared);
        assertEquals("Cleared OBC Cutoff (+5.50)", cleared.label);

        EveTestResultFragment.CutoffEvaluation missed = EveTestResultFragment.evaluateCutoffStatus(95.0, "General", cutExam.getCutoffForCategory("General"));
        assertTrue(missed.hasCutoff);
        assertFalse(missed.cleared);
        assertEquals("Below General Cutoff (-10)", missed.label);

        assertFalse(EveTestResultFragment.evaluateCutoffStatus(95.0, "General", null).hasCutoff);

        // 4. Deterministic question fallback ID + new PDF/Chart classes present
        List<EveExamModels.TestQuestion> noIdQs = EveExamRepository.parseQuestionsArray(
                new JSONArray("[{\"questionText\":\"Q without ID\",\"optionA\":\"1\",\"optionB\":\"2\",\"optionC\":\"3\",\"optionD\":\"4\"}]"),
                "ex-cut", "");
        assertEquals("q_1", noIdQs.get(0).id);

        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EvePdfHelper"));
        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EveQuestionTimeChartView"));
        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EveScoreTrendChartView"));

        // 5. Defensive startup constructor guards & JSON null sanitization in TestPlayer / Repo
        EveTestPlayerFragment defaultPlayer = new EveTestPlayerFragment();
        android.os.Bundle emptyBundle = new android.os.Bundle();
        EveTestPlayerFragment bundledPlayer = new EveTestPlayerFragment(emptyBundle);
        assertNotNull(defaultPlayer);
        assertNotNull(bundledPlayer);
        assertFalse(EveTestPlayerFragment.validateStartupSession(
                "ex__t",
                new EveExamModels.StartAttemptResult(false, "", "", 0L, 600, 600, null),
                ""
        ).isEmpty());

        List<EveExamModels.TestQuestion> sanitizedNulls = EveExamRepository.parseQuestionsArray(
                new JSONArray("[{\"id\":\"q_n1\",\"examId\":null,\"topic\":null,\"questionText\":\"Q?\",\"optionA\":\"1\",\"optionB\":\"2\",\"optionC\":\"3\",\"optionD\":\"4\"}]"),
                "fallback-ex",
                "t-1"
        );
        assertEquals(1, sanitizedNulls.size());
        assertEquals("fallback-ex", sanitizedNulls.get(0).examId);
        assertEquals("", sanitizedNulls.get(0).topic);

        // 6. Animated emoji markup roundtrip (offline fallback without native MTProto)
        String rawMarkup = "Hello [tg_emoji:5368324170671202286:🔥] world";
        assertEquals("Hello 🔥 world", EveAnimatedEmojiHelper.stripMarkupToPlainText(rawMarkup));
        CharSequence offlineDecoded = EveAnimatedEmojiHelper.decode(rawMarkup, null, false);
        assertEquals("Hello 🔥 world", offlineDecoded.toString());
        android.text.SpannableStringBuilder fakeSpanText = new android.text.SpannableStringBuilder("Hi ✨");
        org.telegram.ui.Components.AnimatedEmojiSpan span = new org.telegram.ui.Components.AnimatedEmojiSpan(999999L, null);
        span.emoji = "✨";
        fakeSpanText.setSpan(span, 3, 4, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        assertEquals("Hi [tg_emoji:999999:✨]", EveAnimatedEmojiHelper.encode(fakeSpanText));

        // 7. SQLite KV persistence & user-scoped reset verification via EveStorage
        java.io.File tempDb = new java.io.File(
                androidx.test.core.app.ApplicationProvider.getApplicationContext().getCacheDir(),
                "eve_exec_kv_test.db");
        if (tempDb.exists()) tempDb.delete();
        EveStorage kvStorage = EveStorage.createIsolatedForTest(0, tempDb);
        try {
            kvStorage.saveKvCache(EveStorage.KV_APP_CONFIG, "{\"announcementChannelName\":\"Official\"}", false);
            kvStorage.saveKvCache("admin_temp", "{\"count\":1}", true);
            assertTrue(kvStorage.loadKvCache(EveStorage.KV_APP_CONFIG).contains("Official"));
            assertTrue(kvStorage.loadKvCache("admin_temp").contains("1"));
            kvStorage.clearUserData();
            assertTrue(kvStorage.loadKvCache(EveStorage.KV_APP_CONFIG).contains("Official"));
            assertEquals("", kvStorage.loadKvCache("admin_temp"));
        } finally {
            kvStorage.close();
            if (tempDb.exists()) tempDb.delete();
        }

        // 8. EveTestPlayerFragment initialization, lifecycle safety & Start Test action order
        EveExamModels.ExamSummary launchExam = new EveExamModels.ExamSummary(
                "ex-launch", "[tg_emoji:4913925111:🔥] Reasoning", 30, "SSC", 20, "Test 1", "0.25",
                "", "live", 0L, 1, "Hello - Test 1", 0, false, "", "", -1);
        EveExamModels.GeneratedTestSummary launchTest = new EveExamModels.GeneratedTestSummary(
                "gt-1", "ex-launch", "SSC", "Hello - Test 1", "Hello - Test 1", 1000L, "live", 20, 0L);
        EveTestPlayerFragment playerFragment = new EveTestPlayerFragment(launchExam, launchTest);
        assertTrue(playerFragment.onFragmentCreate());
        playerFragment.onResume();
        playerFragment.onPause();
        assertTrue(playerFragment.onBackPressed(false));
        assertNotNull(EveTestPlayerFragment.class.getDeclaredMethod("onResume"));
        assertNotNull(EveTestPlayerFragment.class.getDeclaredMethod("onPause"));
        assertNotNull(EveTestPlayerFragment.class.getDeclaredMethod("onFragmentDestroy"));

        java.util.List<String> dialogActions = org.telegram.ui.eve.exams.EveExamTestsFragment.getLaunchDialogActionOrder();
        assertEquals(java.util.Arrays.asList("Start Test", "Leaderboard", "Cancel"), dialogActions);
        assertEquals(
                java.util.Arrays.asList("Restart", "Leaderboard", "Cancel"),
                org.telegram.ui.eve.exams.EveExamTestsFragment.getLaunchDialogActionOrder(true));
        assertEquals(
                java.util.Arrays.asList("Resume", "Leaderboard", "Cancel"),
                org.telegram.ui.eve.exams.EveExamTestsFragment.getLaunchDialogActionOrder(false, true));
        assertEquals(
                java.util.Arrays.asList("Resume", "Leaderboard", "Cancel"),
                org.telegram.ui.eve.exams.EveExamTestsFragment.getLaunchDialogActionOrder(true, true));

        EveExamModels.ExamSummary negFractionExam = new EveExamModels.ExamSummary(
                "ex-neg", "SSC CGL", 30, "SSC", 20, "Test 1", "1/3",
                "", "live", 0L, 1, "Mock 1", 0, false, "", "", -1);
        assertEquals("20 Questions \u2022 30 Min \u2022 -1/3 Negative",
                EveExamTestsFragment.buildLaunchDialogMetadata(negFractionExam, launchTest));
        EveExamModels.ExamSummary noNegExam = new EveExamModels.ExamSummary(
                "ex-noneg", "SSC CGL", 30, "SSC", 20, "Test 1", "0",
                "", "live", 0L, 1, "Mock 1", 0, false, "", "", -1);
        assertEquals("20 Questions \u2022 30 Min \u2022 No Negative",
                EveExamTestsFragment.buildLaunchDialogMetadata(noNegExam, launchTest));

        // 9. Animated avatar descriptor (tg_anim & tg_anim_st) roundtrip & AvatarConstructor local-only unlock flag
        String animDesc = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(
                5368324170671202286L, new int[] { 0xFF1A73E8, 0xFF8E24AA });
        assertEquals("tg_anim:5368324170671202286:FF1A73E8,FF8E24AA", animDesc);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec parsedAnim = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(animDesc);
        assertNotNull(parsedAnim);
        assertFalse(parsedAnim.isSticker);
        assertEquals(5368324170671202286L, parsedAnim.documentId);
        assertEquals(2, parsedAnim.backgroundColors.length);
        org.telegram.tgnet.TLRPC.VideoSize tlMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(parsedAnim);
        assertTrue(tlMarkup instanceof org.telegram.tgnet.TLRPC.TL_videoSizeEmojiMarkup);
        assertEquals(5368324170671202286L, ((org.telegram.tgnet.TLRPC.TL_videoSizeEmojiMarkup) tlMarkup).emoji_id);

        String stickerAnimDesc = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                987654321L, 112233445566L, 555666777L, new int[] { 0xFF1A73E8, 0xFF8E24AA });
        assertEquals("tg_anim_st:987654321:112233445566:555666777:1A73E8,8E24AA", stickerAnimDesc);
        assertTrue(stickerAnimDesc.length() <= 128);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec parsedSticker = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(stickerAnimDesc);
        assertNotNull(parsedSticker);
        assertTrue(parsedSticker.isSticker);
        assertEquals(987654321L, parsedSticker.stickersetId);
        assertEquals(112233445566L, parsedSticker.stickersetAccessHash);
        assertEquals(555666777L, parsedSticker.stickerId);
        org.telegram.tgnet.TLRPC.VideoSize stMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(parsedSticker);
        assertTrue(stMarkup instanceof org.telegram.tgnet.TLRPC.TL_videoSizeStickerMarkup);
        org.telegram.tgnet.TLRPC.TL_videoSizeStickerMarkup stTyped = (org.telegram.tgnet.TLRPC.TL_videoSizeStickerMarkup) stMarkup;
        assertEquals(555666777L, stTyped.sticker_id);
        assertNotNull(stTyped.stickerset);
        assertEquals(987654321L, stTyped.stickerset.id);
        assertEquals(112233445566L, stTyped.stickerset.access_hash);

        assertNotNull(org.telegram.ui.Components.AvatarConstructorFragment.class.getMethod("setEveLocalAvatarMode", boolean.class));
        assertNotNull(org.telegram.ui.Components.ImageUpdater.class.getMethod("setEveLocalAvatarMode", boolean.class));
        assertNotNull(org.telegram.ui.Components.ImageUpdater.class.getMethod("isEveLocalAvatarMode"));

        // 10. Mapper preserves [tg_emoji] for DialogCell, filters cleanly by stripped text, and keeps zero-date for 01.01.70 fix
        org.telegram.ui.Cells.DialogCell.CustomDialog emojiDialog =
                org.telegram.ui.eve.exams.EveExamDialogsMapper.toCustomDialog(launchExam);
        assertEquals("[tg_emoji:4913925111:🔥] Reasoning", emojiDialog.name);
        assertEquals(0, emojiDialog.date);
        assertEquals(1, org.telegram.ui.eve.exams.EveExamDialogsMapper.filterExams(
                java.util.Collections.singletonList(launchExam), "reasoning").size());

        EveExamRepository.AnnouncementChannelSummary chSum = new EveExamRepository.AnnouncementChannelSummary(
                "News [tg_emoji:123:📢]", "/api/admin/announcement-channel/avatar", "Hi", 0, 0L, 0, animDesc);
        org.telegram.ui.Cells.DialogCell.CustomDialog chDialog =
                org.telegram.ui.eve.exams.EveExamDialogsMapper.toAnnouncementChannelDialog(chSum);
        assertEquals("News [tg_emoji:123:📢]", chDialog.name);
        assertEquals(animDesc, chDialog.avatarEmoji);
        assertEquals(0, chDialog.date);

        // 11. EveTestPlayerFragment null-safe title/createView, Smart Mock Test rows & compact Banner height lock
        assertEquals("Hello - Test 1", EveTestPlayerFragment.resolveSafeTitle(launchExam, launchTest));
        assertEquals("Mock Test", EveTestPlayerFragment.resolveSafeTitle(null, null));
        assertTrue(playerFragment.createView(null) == null);

        EveExamTestsFragment.SmartTestRowMeta unattemptedDefault =
                EveExamTestsFragment.buildSmartTestRowMeta(launchTest, launchExam, null, 2000L);
        assertEquals("", unattemptedDefault.subtitle);
        assertEquals("Start Test", unattemptedDefault.badge);
        assertEquals(EveExamChatRowCell.BADGE_BLUE, unattemptedDefault.badgeStyle);

        EveExamModels.GeneratedTestSummary customCountTest = new EveExamModels.GeneratedTestSummary(
                "gt-custom", "ex-launch", "SSC", "Mini Test 2", "Mini Test 2", 1000L, "live", 15, 0L);
        EveExamTestsFragment.SmartTestRowMeta unattemptedCustom =
                EveExamTestsFragment.buildSmartTestRowMeta(customCountTest, launchExam, null, 2000L);
        assertEquals("15 Qs", unattemptedCustom.subtitle);
        assertEquals("Start Test", unattemptedCustom.badge);

        EveExamModels.AttemptResult sampleAttempt = new EveExamModels.AttemptResult(
                "att-1", "ex-launch__gt-1", "SSC", "SSC", "Student",
                16.5, 20, 17, 2, 1, 5000L, 600, 1, java.util.Collections.emptyList());
        EveExamTestsFragment.SmartTestRowMeta attemptedMeta =
                EveExamTestsFragment.buildSmartTestRowMeta(launchTest, launchExam, sampleAttempt, 2000L);
        assertEquals("Completed", attemptedMeta.subtitle);
        assertFalse(attemptedMeta.subtitle.contains("Scored"));
        assertFalse(attemptedMeta.subtitle.contains("%"));
        assertEquals("Restart", attemptedMeta.badge);
        assertEquals(EveExamChatRowCell.BADGE_GREEN, attemptedMeta.badgeStyle);

        EveExamModels.AttemptSessionSummary pausedSession = new EveExamModels.AttemptSessionSummary(
                "ex-launch__gt-1", "PAUSED", 1000L, 1800, 240, 1240L, "cid-1", false);
        EveExamTestsFragment.SmartTestRowMeta resumedFreshMeta =
                EveExamTestsFragment.buildSmartTestRowMeta(launchTest, launchExam, null, pausedSession, 2000L);
        assertEquals("Resume", resumedFreshMeta.badge);
        assertEquals(EveExamChatRowCell.BADGE_ORANGE, resumedFreshMeta.badgeStyle);
        assertEquals("In progress \u2022 Tap to resume", resumedFreshMeta.subtitle);

        EveExamTestsFragment.SmartTestRowMeta resumedAttemptedMeta =
                EveExamTestsFragment.buildSmartTestRowMeta(launchTest, launchExam, sampleAttempt, pausedSession, 2000L);
        assertEquals("Resume", resumedAttemptedMeta.badge);
        assertEquals(EveExamChatRowCell.BADGE_ORANGE, resumedAttemptedMeta.badgeStyle);

        java.util.List<EveExamModels.LeaderboardEntry> lbEntries = java.util.Arrays.asList(
                new EveExamModels.LeaderboardEntry("u1", "ex-launch", "SSC", "Aarav", 96, 100, 96, 1000L, 500),
                new EveExamModels.LeaderboardEntry("u2", "ex-launch", "SSC", "Diya", 92, 100, 92, 1000L, 510),
                new EveExamModels.LeaderboardEntry("u3", "ex-launch", "SSC", "Kabir", 88, 100, 88, 1000L, 520),
                new EveExamModels.LeaderboardEntry("u4", "ex-launch", "SSC", "Me", 74, 100, 74, 1000L, 530));
        EveExamModels.LeaderboardBundle lbBundle = new EveExamModels.LeaderboardBundle(
                lbEntries,
                new EveExamModels.LeaderboardStats(24, 96, 65, 4, 74.0, 530, 83.3));
        EveExamTestsFragment.LeaderboardPreviewMeta previewMeta =
                EveExamTestsFragment.buildLeaderboardPreviewMeta(lbBundle, "u4");
        assertEquals(24, previewMeta.participants);
        assertEquals(3, previewMeta.topThree.size());
        assertEquals("Aarav", previewMeta.topThree.get(0).displayName);
        assertEquals("96/100", previewMeta.topThree.get(0).scoreLabel);
        assertEquals("Your Rank #4", previewMeta.rankPillText);
        assertTrue(previewMeta.footerText.contains("#4 of 24"));

        EveExamModels.GeneratedTestSummary draftTest = new EveExamModels.GeneratedTestSummary(
                "gt-draft", "ex-launch", "SSC", "Draft 3", "Draft 3", 1000L, "paused", 20, 0L);
        assertEquals("Draft", EveExamTestsFragment.buildSmartTestRowMeta(draftTest, launchExam, null, 2000L).badge);

        assertEquals(EveHomeBannerCarouselView.computeBannerHeightPx() + org.telegram.messenger.AndroidUtilities.dp(12),
                EveHomeBannerCarouselView.computeTotalHeightPx(1));
        assertEquals(EveHomeBannerCarouselView.computeBannerHeightPx() + org.telegram.messenger.AndroidUtilities.dp(24),
                EveHomeBannerCarouselView.computeTotalHeightPx(3));

        // 12. Phase 3: Clean Telegram Chat-List UI (EveSubExamsFragment & EveExamTestsFragment using EveExamChatRowCell)
        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EveExamChatRowCell"));
        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EveExamChatRowCell$Payload"));
        assertNotNull(Class.forName("org.telegram.ui.eve.exams.EveExamChatRowCell$Factory"));

        java.util.Map<String, Double> cutoffs = new java.util.HashMap<>();
        cutoffs.put("General", 15.0);
        cutoffs.put("OBC", 13.5);
        EveExamModels.ExamSummary channelExam = new EveExamModels.ExamSummary(
                "ex-ch", "SSC CGL Tier 1", 60, "SSC", 20, "Mock 1", "0.25",
                "", "live", 1700000000000L, 2, "Mock 2", 1700000, true,
                "", "", -1, "/api/exams/ex-ch/syllabus", "ssc.pdf", cutoffs);
        EveExamModels.ExamSummary childSubExam = new EveExamModels.ExamSummary(
                "sub-quant", "Quant Speed Drill", 25, "SSC", 20, "Drill 1", "0.25",
                "ex-ch", "live", 1700000000000L, 3, "Drill 1", 1700000);

        org.telegram.ui.eve.exams.EveExamChatRowCell.Payload subRowPayload =
                new org.telegram.ui.eve.exams.EveExamChatRowCell.Payload(
                        childSubExam.id,
                        childSubExam.examName,
                        org.telegram.ui.eve.exams.EveExamDialogsMapper.buildExamSubtitle(childSubExam),
                        childSubExam.avatarUrl,
                        childSubExam.avatarEmoji,
                        childSubExam.avatarColor,
                        String.valueOf(childSubExam.liveTestCount),
                        org.telegram.ui.eve.exams.EveExamChatRowCell.BADGE_SOLID_COUNTER);
        assertEquals("Quant Speed Drill", subRowPayload.title);
        assertEquals("3", subRowPayload.badge);
        assertEquals(org.telegram.ui.eve.exams.EveExamChatRowCell.BADGE_SOLID_COUNTER, subRowPayload.badgeStyle);

        org.telegram.ui.eve.exams.EveSubExamsFragment subFrag =
                new org.telegram.ui.eve.exams.EveSubExamsFragment(channelExam);
        assertTrue(subFrag.onFragmentCreate());
        subFrag.onResume();
        subFrag.onPause();
        assertTrue(subFrag.onBackPressed(false));

        EveExamTestsFragment testsFrag = new EveExamTestsFragment(channelExam);
        assertTrue(testsFrag.onFragmentCreate());
        testsFrag.onResume();
        testsFrag.onPause();
        assertTrue(testsFrag.onBackPressed(false));

        // 13. Task 2 & Task 4: Full Emoji/Stickers EditTextEmoji API, Announcements lifecycle, Broadcasts crash guards & title-free broadcasts
        assertNotNull(org.telegram.ui.Components.EditTextEmoji.class.getMethod("setAllowStickers", boolean.class));
        assertNotNull(org.telegram.ui.Components.EditTextEmoji.class.getMethod("setAllowSearch", boolean.class));
        assertNotNull(org.telegram.ui.Components.EditTextEmoji.class.getMethod(
                "setStickerSelectedListener",
                org.telegram.ui.Components.EditTextEmoji.StickerSelectedListener.class));

        org.telegram.ui.eve.admin.EveAdminBroadcastsFragment adminBcFrag =
                new org.telegram.ui.eve.admin.EveAdminBroadcastsFragment();
        assertNotNull(adminBcFrag);

        // Verify EmojiHostSizeNotifierFrameLayout safely handles non-FrameLayout child LayoutParams without ClassCastException
        android.content.Context testCtx = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout emojiHost =
                new EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout(testCtx);
        android.view.View nonFrameChild = new android.view.View(testCtx);
        nonFrameChild.setLayoutParams(new android.view.ViewGroup.MarginLayoutParams(100, 40));
        emojiHost.addView(nonFrameChild);
        emojiHost.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY));
        emojiHost.layout(0, 0, 400, 600);

        // Verify title-free emoji-only and sticker-only BroadcastItem parsing
        org.json.JSONArray bcArr = new org.json.JSONArray()
                .put(new org.json.JSONObject()
                        .put("id", "bc-emoji")
                        .put("title", "")
                        .put("message", "[tg_emoji:5368324170671202286:🔥]")
                        .put("sentAt", 1700000000000L))
                .put(new org.json.JSONObject()
                        .put("id", "bc-sticker")
                        .put("title", "")
                        .put("message", "")
                        .put("stickerDocId", "5368324170671202286")
                        .put("stickerAccessHash", "9876543210")
                        .put("stickerDcId", 2)
                        .put("stickerEmoji", "🚀")
                        .put("sentAt", 1700000001000L));
        java.util.List<EveExamModels.BroadcastItem> parsedStudentBc = EveExamRepository.parseBroadcastsArray(bcArr);
        assertEquals(2, parsedStudentBc.size());
        assertEquals("", parsedStudentBc.get(0).title);
        assertEquals("[tg_emoji:5368324170671202286:🔥]", parsedStudentBc.get(0).message);
        assertFalse(parsedStudentBc.get(0).hasSticker());
        assertEquals("", parsedStudentBc.get(1).title);
        assertEquals("", parsedStudentBc.get(1).message);
        assertTrue(parsedStudentBc.get(1).hasSticker());
        assertEquals("5368324170671202286", parsedStudentBc.get(1).stickerDocId);

        java.util.List<org.telegram.ui.eve.admin.EveAdminModels.BroadcastItem> parsedAdminBc =
                org.telegram.ui.eve.admin.EveAdminModels.BroadcastItem.parseList(bcArr);
        assertEquals(2, parsedAdminBc.size());
        assertEquals("", parsedAdminBc.get(0).title);
        assertEquals("", parsedAdminBc.get(1).title);
        assertEquals("5368324170671202286", parsedAdminBc.get(1).stickerDocId);

        // Virtual Rooms Phase A: immutable BroadcastItem helpers + virtual peer mapping intact
        EveExamModels.BroadcastItem reacted = parsedStudentBc.get(0)
                .withReactionUpdate(java.util.Collections.singletonMap("❤️", 3), "❤️")
                .withPinned(true)
                .withEditedContent("", "Updated announcement");
        assertTrue(reacted.isPinned);
        assertEquals("❤️", reacted.myReaction);
        assertEquals(Integer.valueOf(3), reacted.reactions.get("❤️"));
        assertEquals("Updated announcement", reacted.message);

        // Phase 3 LeaderboardTheme: global vs per-exam override, JSON roundtrip, and admin editor construction
        EveExamModels.LeaderboardTheme globalLbTheme = EveExamModels.LeaderboardTheme.fromJson(
                new org.json.JSONObject()
                        .put("heroIcon", "tg_anim:1001")
                        .put("rank1Icon", "[tg_emoji:2001:🥇]")
                        .put("rank2Icon", "")
                        .put("rank3Icon", ""));
        assertEquals("tg_anim:1001", globalLbTheme.heroIcon);
        assertTrue(globalLbTheme.hasCustomIcons());
        EveExamModels.LeaderboardTheme partialOverride = new EveExamModels.LeaderboardTheme(
                "tg_anim_st:9001:10:20", "", "[tg_emoji:2002:🥈]", "");
        EveExamModels.LeaderboardTheme resolved = partialOverride.resolveOver(globalLbTheme);
        assertEquals("tg_anim_st:9001:10:20", resolved.heroIcon);
        assertEquals("[tg_emoji:2001:🥇]", resolved.rank1Icon);
        assertEquals("[tg_emoji:2002:🥈]", resolved.rank2Icon);
        assertEquals(resolved, EveExamModels.LeaderboardTheme.fromJson(resolved.toJson()));

        EveExamModels.LeaderboardBundle themedBundle = new EveExamModels.LeaderboardBundle(
                java.util.Collections.emptyList(), null, resolved);
        assertEquals(resolved, themedBundle.theme);
        EveLeaderboardFragment themedLbFrag = new EveLeaderboardFragment("exam-1", "UPSC Prelims");
        assertNotNull(themedLbFrag);
        org.telegram.ui.eve.admin.EveAdminLeaderboardThemeFragment globalThemeEditor =
                new org.telegram.ui.eve.admin.EveAdminLeaderboardThemeFragment();
        assertNotNull(globalThemeEditor);
        org.telegram.ui.eve.admin.EveAdminLeaderboardThemeFragment examThemeEditor =
                new org.telegram.ui.eve.admin.EveAdminLeaderboardThemeFragment(
                        new org.telegram.ui.eve.admin.EveAdminModels.AdminExamItem(
                                "ex-1", "UPSC Prelims", "GS", 60, 100, "Test 1", "0", "live", "")
                                .withLeaderboardTheme(resolved),
                        null);
        assertNotNull(examThemeEditor);
    }

    @Test
    public void dynamicCutoffsAndBilingualPreferences_endToEndContracts() throws Exception {
        // 1. Parse live dynamicCutoffs + cutoffSource from /api/leaderboard/stats payload
        JSONObject statsJson = new JSONObject("{"
                + "\"participants\":42,\"topperScore\":141.5,\"averageScore\":98.4,"
                + "\"myRank\":7,\"myScore\":120.0,\"myTimeSeconds\":1520,\"myPercentile\":85.4,"
                + "\"cutoffSource\":\"auto\","
                + "\"dynamicCutoffs\":{\"General\":112.5,\"OBC\":101.5,\"EWS\":104.5,\"SC\":90.0,\"ST\":83.5}"
                + "}");
        EveExamModels.LeaderboardStats stats = EveExamRepository.parseLeaderboardStats(statsJson);
        assertNotNull(stats);
        assertEquals("auto", stats.cutoffSource);
        assertEquals(Double.valueOf(101.5), stats.getCutoffForCategory("OBC"));
        assertEquals(Double.valueOf(112.5), stats.getCutoffForCategory("UnknownCategory"));

        // 2. Manual override on ExamSummary takes precedence; missing manual cutoff falls back to live dynamic cutoff
        EveExamModels.ExamSummary dynamicExam = new EveExamModels.ExamSummary(
                "ex-dyn", "SSC CGL Tier 1", 60, "SSC", 100, "Mock 1", "0.25", "", "live",
                0L, 1, "Mock 1", 0);
        assertTrue(dynamicExam.isBilingual());
        assertEquals("bilingual", dynamicExam.aiLanguage);
        assertEquals(Double.valueOf(101.5),
                EveTestResultFragment.resolveCutoffForStudent(dynamicExam, stats, "OBC"));
        EveTestResultFragment.CutoffEvaluation autoEval = EveTestResultFragment.evaluateCutoffStatus(
                105.0, "OBC", EveTestResultFragment.resolveCutoffForStudent(dynamicExam, stats, "OBC"), true, false);
        assertTrue(autoEval.hasCutoff);
        assertTrue(autoEval.cleared);
        assertTrue(autoEval.isDynamic);
        assertFalse(autoEval.calibrating);
        assertTrue(autoEval.label.startsWith("Auto Cutoff (OBC)"));

        EveTestResultFragment.CutoffEvaluation calEval = EveTestResultFragment.evaluateCutoffStatus(
                105.0, "OBC", null, true, true);
        assertTrue(calEval.hasCutoff);
        assertTrue(calEval.calibrating);
        assertTrue(calEval.label.contains("Calibrating"));

        Map<String, Double> manualMap = new HashMap<>();
        manualMap.put("OBC", 110.0);
        EveExamModels.ExamSummary manualExam = new EveExamModels.ExamSummary(
                "ex-man", "SSC CGL Tier 1", 60, "SSC", 100, "Mock 1", "0.25", "", "live",
                0L, 1, "Mock 1", 0, false, "", "", -1, "", "", manualMap, 1, "english");
        assertFalse(manualExam.isBilingual());
        assertEquals(Double.valueOf(110.0),
                EveTestResultFragment.resolveCutoffForStudent(manualExam, stats, "OBC"));
        EveTestResultFragment.CutoffEvaluation manEval = EveTestResultFragment.evaluateCutoffStatus(
                105.0, "OBC", 110.0, false, false);
        assertTrue(manEval.label.startsWith("Target Cutoff (OBC)"));

        // 3. Test Player bilingual constructor + Admin manual cutoff override toggle builder
        EveExamModels.GeneratedTestSummary launchTest = new EveExamModels.GeneratedTestSummary(
                "t-dyn", "ex-dyn", "Mock 1", "Mock 1", "live", 0L, "", 100, 0L);
        EveTestPlayerFragment playerHi = new EveTestPlayerFragment(dynamicExam, launchTest, true);
        assertNotNull(playerHi);

        // 4. Rebuilt Test Player detailed palette state, timers & ActionBar/swipe-back contracts
        assertEquals(
                EveTestPlayerFragment.DetailedPaletteState.UNATTEMPTED,
                EveTestPlayerFragment.resolveDetailedPaletteState(false, false, false));
        assertEquals(
                EveTestPlayerFragment.DetailedPaletteState.VISITED,
                EveTestPlayerFragment.resolveDetailedPaletteState(false, false, true));
        assertEquals(
                EveTestPlayerFragment.DetailedPaletteState.ANSWERED,
                EveTestPlayerFragment.resolveDetailedPaletteState(true, false, true));
        assertEquals(
                EveTestPlayerFragment.DetailedPaletteState.MARKED,
                EveTestPlayerFragment.resolveDetailedPaletteState(false, true, true));
        assertEquals(
                EveTestPlayerFragment.DetailedPaletteState.ANSWERED_AND_MARKED,
                EveTestPlayerFragment.resolveDetailedPaletteState(true, true, true));
        assertEquals("0:00", EveTestPlayerFragment.formatPerQuestionTime(0));
        assertEquals("0:09", EveTestPlayerFragment.formatPerQuestionTime(9));
        assertEquals("2:05", EveTestPlayerFragment.formatPerQuestionTime(125));
        assertEquals("05:00", EveTestPlayerFragment.formatCountdownTime(300));
        assertEquals("1:01:05", EveTestPlayerFragment.formatCountdownTime(3665));
        assertTrue(playerHi.isSwipeBackEnabled(null));

        String[] cats = new String[] { "General", "OBC", "SC", "ST", "EWS" };
        String[] rawVals = new String[] { "115", "105.5", "", "abc", "108" };
        assertTrue(org.telegram.ui.eve.admin.EveAdminExamEditorFragment.buildCutoffOverrideMap(false, cats, rawVals).isEmpty());
        Map<String, Double> builtManual = org.telegram.ui.eve.admin.EveAdminExamEditorFragment.buildCutoffOverrideMap(true, cats, rawVals);
        assertEquals(Double.valueOf(115.0), builtManual.get("General"));
        assertEquals(Double.valueOf(105.5), builtManual.get("OBC"));
        assertEquals(Double.valueOf(108.0), builtManual.get("EWS"));
        assertFalse(builtManual.containsKey("ST"));
    }

    @Test
    public void resultDetailAnalyticsAndBreakdown_computeCorrectMetricsAndDegradeGracefully() {
        List<EveExamModels.AttemptAnswerReview> answers = Arrays.asList(
                new EveExamModels.AttemptAnswerReview(
                        "q1", 1, "Q1", "", "A", "OptA", "", "A", "OptA", "", "Exp1", "", "Polity", false, 15),
                new EveExamModels.AttemptAnswerReview(
                        "q2", 2, "Q2", "", "B", "OptB", "", "C", "OptC", "", "Exp2", "", "Polity", false, 45),
                new EveExamModels.AttemptAnswerReview(
                        "q3", 3, "Q3", "", "C", "OptC", "", "D", "OptD", "", "Exp3", "", "History", true, 65),
                new EveExamModels.AttemptAnswerReview(
                        "q4", 4, "Q4", "", "", "", "", "A", "OptA", "", "Exp4", "", "Geography", false, 0)
        );
        EveExamModels.AttemptResult result = new EveExamModels.AttemptResult(
                "att-1", "ex-1__t-1", "SSC CGL Mock 1", "SSC", "Student",
                0.5, 4, 1, 2, 1, 1733200000000L, 125, 1, answers);
        EveExamModels.ExamSummary exam = new EveExamModels.ExamSummary(
                "ex-1", "SSC CGL", 60, "SSC", 4, "Mock 1", "0.25", "", "live", 0L, 1, "Mock 1", 0);

        EveResultDetailFragment.MarkingBreakdown breakdown =
                EveResultDetailFragment.computeMarkingBreakdown(result, exam);
        assertEquals(1, breakdown.correctCount);
        assertEquals(2, breakdown.wrongCount);
        assertEquals(1, breakdown.unattemptedCount);
        assertEquals(1.0, breakdown.positiveMarks, 0.001);
        assertEquals(0.5, breakdown.negativeDeduction, 0.001);
        assertEquals(0.5, breakdown.netScore, 0.001);
        assertTrue(breakdown.negativeRuleLabel.contains("-0.25"));

        List<EveResultDetailFragment.TopicBreakdown> topics =
                EveResultDetailFragment.buildTopicBreakdowns(answers);
        assertEquals(3, topics.size());
        // Weakest first: History (0%, 1 wrong), Geography (0%, 0 wrong), Polity (50%)
        assertEquals("History", topics.get(0).topic);
        assertEquals(0, topics.get(0).accuracyPercent);
        assertEquals("Geography", topics.get(1).topic);
        assertEquals("Polity", topics.get(2).topic);
        assertEquals(50, topics.get(2).accuracyPercent);

        List<EveResultDetailFragment.TopicBreakdown> noTopics =
                EveResultDetailFragment.buildTopicBreakdowns(Collections.singletonList(
                        new EveExamModels.AttemptAnswerReview(
                                "q0", 1, "Q", "", "A", "A", "", "A", "A", "", "", "", "", false, 10)));
        assertTrue(noTopics.isEmpty());

        List<EveExamModels.AttemptAnswerReview> slowest =
                EveResultDetailFragment.buildSlowestQuestions(answers, 2);
        assertEquals(2, slowest.size());
        assertEquals(3, slowest.get(0).number);
        assertEquals(65, slowest.get(0).timeTakenSeconds);
        assertEquals(2, slowest.get(1).number);

        EveExamModels.AttemptResult older = new EveExamModels.AttemptResult(
                "att-0", "ex-1__t-1", "SSC CGL Mock 1", "SSC", "Student",
                2.5, 4, 3, 1, 0, 1733100000000L, 110, 1, Collections.emptyList());
        EveResultDetailFragment.HistoricalSummary hist =
                EveResultDetailFragment.computeHistoricalSummary(Arrays.asList(older, result), result, "ex-1__t-1");
        assertEquals(2, hist.attemptsCount);
        assertEquals(2.5, hist.bestScore, 0.001);
        assertEquals(1.5, hist.averageScore, 0.001);
        assertTrue(hist.hasMultipleAttempts);

        EveTestResultFragment resultFrag = new EveTestResultFragment(exam, null, "ex-1__t-1", result);
        assertEquals(EveTestResultFragment.MODE_HUB, resultFrag.getMode());
        assertTrue(resultFrag.isHubMode());
        EveResultDetailFragment detailFrag = new EveResultDetailFragment(
                EveResultDetailFragment.MODE_STATISTICS, exam, null, "ex-1__t-1", result, null);
        assertNotNull(resultFrag);
        assertNotNull(detailFrag);
    }

    @Test
    public void testResultHubAndSubScreens_emitThreeCardHubAndSingleListGlass() throws Exception {
        Context ctx = ApplicationProvider.getApplicationContext();
        List<EveExamModels.AttemptAnswerReview> answers = Arrays.asList(
                new EveExamModels.AttemptAnswerReview(
                        "q1", 1, "Q1", "", "A", "OptA", "", "A", "OptA", "", "Exp1", "", "Polity", false, 15),
                new EveExamModels.AttemptAnswerReview(
                        "q2", 2, "Q2", "", "B", "OptB", "", "C", "OptC", "", "Exp2", "", "History", false, 30)
        );
        EveExamModels.AttemptResult result = new EveExamModels.AttemptResult(
                "att-hub-1", "ex-hub__t-1", "SSC CGL Mock 1", "SSC", "Student",
                0.75, 2, 1, 1, 0, 1733200000000L, 45, 1, answers);
        EveExamModels.ExamSummary exam = new EveExamModels.ExamSummary(
                "ex-hub", "SSC CGL", 60, "SSC", 2, "Mock 1", "0.25", "", "live", 0L, 1, "Mock 1", 0);

        java.lang.reflect.Method getGlassLv = EveTestResultFragment.class.getDeclaredMethod("getListViewForSimpleGlass");
        getGlassLv.setAccessible(true);
        java.lang.reflect.Field lvField = EveTestResultFragment.class.getDeclaredField("listView");
        lvField.setAccessible(true);
        java.lang.reflect.Field sabField = org.telegram.ui.ActionBar.BaseFragment.class.getDeclaredField("simpleActionBar");
        sabField.setAccessible(true);
        java.lang.reflect.Method fillItems = EveTestResultFragment.class.getDeclaredMethod(
                "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);

        // 1. Hub mode: 3-card layout, single RecyclerListView under simpleGlass, no duplicate overflow menu
        EveTestResultFragment hub = new EveTestResultFragment(exam, null, "ex-hub__t-1", result);
        sabField.set(hub, hub.createSimpleActionBar(ctx));
        View hubRoot = hub.createView(ctx);
        try {
            assertNotNull(hubRoot);
            org.telegram.ui.Components.RecyclerListView hubList =
                    (org.telegram.ui.Components.RecyclerListView) lvField.get(hub);
            assertNotNull(hubList);
            assertTrue(hubList == getGlassLv.invoke(hub));
            org.junit.Assert.assertNull("Non-bilingual Hub must not render duplicate overflow menu",
                    hub.getSimpleActionBar().getMenu());

            java.util.ArrayList<org.telegram.ui.Components.UItem> items = new java.util.ArrayList<>();
            fillItems.invoke(hub, items, null);
            java.util.List<Integer> positiveIds = new java.util.ArrayList<>();
            java.util.List<Integer> shadowIndices = new java.util.ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                org.telegram.ui.Components.UItem u = items.get(i);
                if (u.id > 0) positiveIds.add(u.id);
                if (u.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW) {
                    shadowIndices.add(i);
                    assertTrue("Hub shadows must be blank section separators",
                            u.text == null || u.text.length() == 0);
                }
            }
            // Card 1: 172 (Review), 171 (Overview), 173 (Leaderboard) | shadow | Card 2: 174 (View Result PDF) | shadow | Card 3: 175 (Retake Test) | shadow
            assertEquals(Arrays.asList(172, 171, 173, 174, 175), positiveIds);
            assertEquals("Hub must separate 3 cards with 2 inter-card shadows + 1 trailing shadow", 3, shadowIndices.size());
            assertEquals(173, items.get(shadowIndices.get(0) - 1).id);
            assertEquals(174, items.get(shadowIndices.get(0) + 1).id);
            assertEquals(174, items.get(shadowIndices.get(1) - 1).id);
            assertEquals(175, items.get(shadowIndices.get(1) + 1).id);
            assertEquals(175, items.get(shadowIndices.get(2) - 1).id);
            org.telegram.ui.Components.UItem pdfRow = items.stream().filter(u -> u.id == 174).findFirst().orElse(null);
            assertNotNull(pdfRow);
            assertEquals("View Result PDF", pdfRow.text.toString());
            org.telegram.ui.Components.UItem retakeRow = items.stream().filter(u -> u.id == 175).findFirst().orElse(null);
            assertNotNull(retakeRow);
            assertEquals("Retake Test", retakeRow.text.toString());
            String hubSub = hub.getSimpleActionBar().getSubtitle();
            assertNotNull("Hub subtitle must show concise score summary", hubSub);
            assertTrue("Hub subtitle must show concise score summary: " + hubSub,
                    hubSub.endsWith(": 0.75 / 2"));
        } finally {
            hub.onFragmentDestroy();
        }

        // 2. Overview sub-screen
        EveTestResultFragment overview = new EveTestResultFragment(
                EveTestResultFragment.MODE_OVERVIEW, exam, null, "ex-hub__t-1", result, null);
        sabField.set(overview, overview.createSimpleActionBar(ctx));
        overview.createView(ctx);
        try {
            assertFalse(overview.isHubMode());
            assertTrue(lvField.get(overview) == getGlassLv.invoke(overview));
            org.junit.Assert.assertNull("Overview must not add overflow menu",
                    overview.getSimpleActionBar().getMenu());
            java.util.ArrayList<org.telegram.ui.Components.UItem> ovItems = new java.util.ArrayList<>();
            fillItems.invoke(overview, ovItems, null);
            assertTrue(ovItems.stream().anyMatch(u -> u.id == 100));
            assertTrue(ovItems.stream().anyMatch(u -> u.id == 110));
            assertTrue(ovItems.stream().anyMatch(u -> u.id == 120));
            assertTrue(ovItems.stream().anyMatch(u -> u.id == 130));
            assertTrue(ovItems.stream().anyMatch(u -> u.id == 140));
        } finally {
            overview.onFragmentDestroy();
        }

        // 3. Review sub-screen (populated + empty answers + clean Solution Language value row)
        EveTestResultFragment review = new EveTestResultFragment(
                EveTestResultFragment.MODE_REVIEW, exam, null, "ex-hub__t-1", result, null);
        sabField.set(review, review.createSimpleActionBar(ctx));
        review.createView(ctx);
        try {
            assertTrue(lvField.get(review) == getGlassLv.invoke(review));
            java.util.ArrayList<org.telegram.ui.Components.UItem> revItems = new java.util.ArrayList<>();
            fillItems.invoke(review, revItems, null);
            assertTrue(revItems.stream().anyMatch(u -> u.id == 200));
            assertTrue(revItems.stream().anyMatch(u -> u.id == 210));
            assertTrue(revItems.stream().anyMatch(u -> u.id == 1000));
            org.telegram.ui.Components.UItem hideRow = revItems.stream().filter(u -> u.id == 221).findFirst().orElse(null);
            assertNotNull(hideRow);
            assertEquals("Hide Answers", hideRow.text.toString());
            assertEquals("Off", hideRow.textValue.toString());
        } finally {
            review.onFragmentDestroy();
        }

        EveExamModels.ExamSummary bilingualExam = new EveExamModels.ExamSummary(
                "ex-hub-bi", "SSC CGL", 60, "SSC", 2, "Mock 1", "0.25", "", "live", 0L, 1, "Mock 1", 0,
                false, "", "", -1, "", "", Collections.emptyMap(), 1, "bilingual");
        EveTestResultFragment biReview = new EveTestResultFragment(
                EveTestResultFragment.MODE_REVIEW, bilingualExam, null, "ex-hub-bi__t-1", result, null);
        sabField.set(biReview, biReview.createSimpleActionBar(ctx));
        biReview.createView(ctx);
        try {
            assertNotNull("Bilingual Review must provide language toggle action",
                    biReview.getSimpleActionBar().getMenu());
            java.util.ArrayList<org.telegram.ui.Components.UItem> biItems = new java.util.ArrayList<>();
            fillItems.invoke(biReview, biItems, null);
            org.telegram.ui.Components.UItem langRow = biItems.stream().filter(u -> u.id == 220).findFirst().orElse(null);
            assertNotNull(langRow);
            assertEquals("Solution Language", langRow.text.toString());
            assertNotNull(langRow.textValue);
        } finally {
            biReview.onFragmentDestroy();
        }

        EveExamModels.AttemptResult noAnswerResult = new EveExamModels.AttemptResult(
                "att-empty", "ex-hub__t-1", "SSC CGL Mock 1", "SSC", "Student",
                0.0, 2, 0, 0, 2, 1733200000000L, 10, 1, Collections.emptyList());
        EveTestResultFragment emptyReview = new EveTestResultFragment(
                EveTestResultFragment.MODE_REVIEW, exam, null, "ex-hub__t-1", noAnswerResult, null);
        sabField.set(emptyReview, emptyReview.createSimpleActionBar(ctx));
        emptyReview.createView(ctx);
        try {
            java.util.ArrayList<org.telegram.ui.Components.UItem> emptyRevItems = new java.util.ArrayList<>();
            fillItems.invoke(emptyReview, emptyRevItems, null);
            assertTrue(emptyRevItems.stream().anyMatch(u ->
                    u.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW
                            && u.text != null && u.text.toString().contains("No question review data")));
        } finally {
            emptyReview.onFragmentDestroy();
        }

        // 4. Unified Leaderboard flow: Hub row opens EveLeaderboardFragment directly (no MODE_LEADERBOARD)
        org.telegram.ui.Components.UItem hubLbRow = null;
        EveTestResultFragment hubCheck = new EveTestResultFragment(exam, null, "ex-hub__t-1", result);
        sabField.set(hubCheck, hubCheck.createSimpleActionBar(ctx));
        hubCheck.createView(ctx);
        try {
            java.util.ArrayList<org.telegram.ui.Components.UItem> checkItems = new java.util.ArrayList<>();
            fillItems.invoke(hubCheck, checkItems, null);
            hubLbRow = checkItems.stream().filter(u -> u.id == 173).findFirst().orElse(null);
            assertNotNull("Hub must include Leaderboard row when enabled", hubLbRow);
            assertEquals("Rankings & batch comparison", hubLbRow.subtext.toString());
            assertFalse("Hub Leaderboard subtitle must never flash Loading...",
                    hubLbRow.subtext.toString().contains("Loading"));
        } finally {
            hubCheck.onFragmentDestroy();
        }

        // Verify Overall overflow menu appears ONLY on scoped test/exam leaderboards (never on "overall" or synthetic preview)
        assertTrue(EveLeaderboardFragment.shouldShowOverallOverflowMenu("ex-hub__t-1", false));
        assertFalse(EveLeaderboardFragment.shouldShowOverallOverflowMenu("overall", false));
        assertFalse(EveLeaderboardFragment.shouldShowOverallOverflowMenu("OVERALL", false));
        assertFalse(EveLeaderboardFragment.shouldShowOverallOverflowMenu("ex-hub__t-1", true));

        EveLeaderboardFragment scopedLb = new EveLeaderboardFragment("ex-hub__t-1", "SSC Mock", false);
        sabField.set(scopedLb, scopedLb.createSimpleActionBar(ctx));
        scopedLb.createView(ctx);
        try {
            assertNotNull("Scoped leaderboard must expose 3-dot overflow menu with Overall item",
                    scopedLb.getSimpleActionBar().getMenu().getItem(11));
        } finally {
            scopedLb.onFragmentDestroy();
        }

        EveLeaderboardFragment overallLb = new EveLeaderboardFragment("overall", "Overall", false);
        sabField.set(overallLb, overallLb.createSimpleActionBar(ctx));
        overallLb.createView(ctx);
        try {
            org.junit.Assert.assertNull("Overall leaderboard must NOT show 3-dot Overall overflow menu",
                    overallLb.getSimpleActionBar().getMenu().getItem(11));
        } finally {
            overallLb.onFragmentDestroy();
        }

        EveExamModels.AttemptResult noLbResult = new EveExamModels.AttemptResult(
                "att-nolb", "ex-hub__t-1", "SSC CGL Mock 1", "SSC", "Student",
                0.0, 2, 0, 0, 2, 1733200000000L, 10, 1, Collections.emptyList(),
                2.0, 0.0, 0.0, 0.0, 2, 0, false, false, 10.0, 1.0, "0", "0", false);
        EveTestResultFragment hubNoLb = new EveTestResultFragment(exam, null, "ex-hub__t-1", noLbResult);
        sabField.set(hubNoLb, hubNoLb.createSimpleActionBar(ctx));
        hubNoLb.createView(ctx);
        try {
            java.util.ArrayList<org.telegram.ui.Components.UItem> noLbItems = new java.util.ArrayList<>();
            fillItems.invoke(hubNoLb, noLbItems, null);
            assertFalse("Hub must hide Leaderboard row when disabled",
                    noLbItems.stream().anyMatch(u -> u.id == 173));
        } finally {
            hubNoLb.onFragmentDestroy();
        }

        // Verify intermediate MODE_LEADERBOARD constant is removed (only Hub/Overview/Review exist)
        boolean hasLegacyLbMode = false;
        try {
            EveTestResultFragment.class.getDeclaredField("MODE_LEADERBOARD");
            hasLegacyLbMode = true;
        } catch (NoSuchFieldException expected) {
            hasLegacyLbMode = false;
        }
        assertFalse("MODE_LEADERBOARD must be removed in favor of direct EveLeaderboardFragment navigation",
                hasLegacyLbMode);

        // 5. ResultCardFactory creates full-width MATCH_PARENT views
        Class<?> cardFactoryCls = Class.forName("org.telegram.ui.eve.exams.EveTestResultFragment$ResultCardFactory");
        java.lang.reflect.Constructor<?> cfCtor = cardFactoryCls.getDeclaredConstructor();
        cfCtor.setAccessible(true);
        Object cardFactory = cfCtor.newInstance();
        java.lang.reflect.Method createViewM = cardFactoryCls.getDeclaredMethod(
                "createView",
                Context.class,
                org.telegram.ui.Components.RecyclerListView.class,
                int.class,
                int.class,
                org.telegram.ui.ActionBar.Theme.ResourcesProvider.class);
        createViewM.setAccessible(true);
        View cardView = (View) createViewM.invoke(cardFactory, ctx, null, 0, 0, null);
        assertNotNull(cardView.getLayoutParams());
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, cardView.getLayoutParams().width);
    }

    @Test
    public void leaderboardEmptyState_marksHeroAndSummaryAsShadowToPreventStrayDivider() throws Exception {
        Class<?> heroFactoryCls = Class.forName("org.telegram.ui.eve.exams.EveLeaderboardFragment$HeroHeaderFactory");
        java.lang.reflect.Constructor<?> heroCtor = heroFactoryCls.getDeclaredConstructor();
        heroCtor.setAccessible(true);
        org.telegram.ui.Components.UItem.UItemFactory<?> heroFactory =
                (org.telegram.ui.Components.UItem.UItemFactory<?>) heroCtor.newInstance();
        assertTrue("HeroHeaderFactory must return isShadow() == true so empty state uses field_carret_empty instead of greydivider_bottom",
                heroFactory.isShadow());

        Class<?> summaryFactoryCls = Class.forName("org.telegram.ui.eve.exams.EveLeaderboardFragment$RankSummaryFactory");
        java.lang.reflect.Constructor<?> summaryCtor = summaryFactoryCls.getDeclaredConstructor();
        summaryCtor.setAccessible(true);
        org.telegram.ui.Components.UItem.UItemFactory<?> summaryFactory =
                (org.telegram.ui.Components.UItem.UItemFactory<?>) summaryCtor.newInstance();
        assertTrue("RankSummaryFactory must return isShadow() == true", summaryFactory.isShadow());

        Context ctx = ApplicationProvider.getApplicationContext();
        EveLeaderboardFragment emptyLb = new EveLeaderboardFragment("ex-empty", "Empty Exam", false);
        emptyLb.createSimpleActionBar(ctx);
        emptyLb.createView(ctx);
        try {
            java.lang.reflect.Field loadingF = EveLeaderboardFragment.class.getDeclaredField("loading");
            loadingF.setAccessible(true);
            loadingF.setBoolean(emptyLb, false);
            java.lang.reflect.Method fillItems = EveLeaderboardFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillItems.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> items = new java.util.ArrayList<>();
            fillItems.invoke(emptyLb, items, null);
            assertEquals("Empty state emits [space, hero, emptyLabel]", 3, items.size());
            assertTrue(org.telegram.ui.Components.UniversalAdapter.isShadow(items.get(0).viewType));
            assertTrue("Hero item must be shadow in UniversalAdapter",
                    org.telegram.ui.Components.UniversalAdapter.isShadow(items.get(1).viewType));
            assertTrue("Empty state label must be non-section shadow factory (no VIEW_TYPE_SHADOW divider bar)",
                    org.telegram.ui.Components.UniversalAdapter.isShadow(items.get(2).viewType));
            assertFalse("Empty state must not use VIEW_TYPE_SHADOW TextInfoPrivacyCell",
                    items.get(2).viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW);
        } finally {
            emptyLb.onFragmentDestroy();
        }
    }

    @Test
    public void leaderboardInteractivityAndFormatting_enforcesStudentVsAdminRules() throws Exception {
        assertFalse(EveLeaderboardFragment.areVisualCardsClickable());
        assertFalse(EveLeaderboardFragment.isInspectionInteractive(false, false));
        assertFalse(EveLeaderboardFragment.isInspectionInteractive(false, true));
        assertFalse(EveLeaderboardFragment.isInspectionInteractive(true, false));
        assertTrue(EveLeaderboardFragment.isInspectionInteractive(true, true));

        assertEquals("", EveLeaderboardFragment.formatRankBadge(1));
        assertEquals("", EveLeaderboardFragment.formatRankBadge(2));
        assertEquals("", EveLeaderboardFragment.formatRankBadge(3));
        assertEquals("4", EveLeaderboardFragment.formatRankBadge(4));
        assertEquals("12", EveLeaderboardFragment.formatRankBadge(12));

        assertEquals("85", EveLeaderboardFragment.formatScore(85.0));
        assertEquals("85.5", EveLeaderboardFragment.formatScore(85.5));
        assertEquals("0", EveLeaderboardFragment.formatScore(0.0));

        EveLeaderboardFragment studentMode = new EveLeaderboardFragment("ex-1", "SSC Mock", false);
        assertFalse(studentMode.isAdminInspectionMode());
        assertTrue(studentMode.isSupportEdgeToEdge());

        // Workstream 1 & 2 contracts: Save & Next -> Submit, progressive strip restore, no ActionBar palette/submit icons, no leaderboard avatars
        assertEquals("Save & Next", EveTestPlayerFragment.resolvePrimaryFooterLabel(false));
        assertEquals("Submit", EveTestPlayerFragment.resolvePrimaryFooterLabel(true));
        assertEquals(7, EveTestPlayerFragment.resolveRestoredFurthestRevealedPos(7, 2, 5, 20));
        assertEquals(9, EveTestPlayerFragment.resolveRestoredFurthestRevealedPos(3, 9, 4, 20));
        assertEquals(11, EveTestPlayerFragment.resolveRestoredFurthestRevealedPos(3, 4, 11, 20));
        assertEquals(0, EveTestPlayerFragment.resolveRestoredFurthestRevealedPos(5, 5, 5, 0));

        boolean hasPaletteMenuField = false;
        boolean hasSubmitMenuField = false;
        for (java.lang.reflect.Field f : EveTestPlayerFragment.class.getDeclaredFields()) {
            if ("ID_PALETTE_MENU".equals(f.getName())) hasPaletteMenuField = true;
            if ("ID_SUBMIT_MENU".equals(f.getName())) hasSubmitMenuField = true;
        }
        assertFalse("ActionBar ID_PALETTE_MENU must be removed", hasPaletteMenuField);
        assertFalse("ActionBar ID_SUBMIT_MENU must be removed", hasSubmitMenuField);

        Class<?> rowViewsCls = Class.forName("org.telegram.ui.eve.exams.EveLeaderboardFragment$RowViews");
        assertNotNull(rowViewsCls.getDeclaredField("dpImageView"));
        assertNotNull(rowViewsCls.getDeclaredField("medalBadgeBox"));
        assertNotNull(rowViewsCls.getDeclaredField("deltaBadge"));
        Class<?> heroHeaderViewsCls = Class.forName("org.telegram.ui.eve.exams.EveLeaderboardFragment$HeroHeaderViews");
        assertNotNull(heroHeaderViewsCls.getDeclaredField("heroAnimView"));
        assertNotNull(heroHeaderViewsCls.getDeclaredField("heroBox"));
        assertNotNull(org.telegram.ui.Components.VectorAvatarThumbDrawable.class.getMethod(
                "setTransparentBackground", boolean.class, int.class));
        assertNotNull(org.telegram.ui.Components.VectorAvatarThumbDrawable.class.getMethod("restartAnimation"));
        assertNotNull(org.telegram.ui.eve.admin.EveAdminAvatarChrome.class.getMethod(
                "replayAnimatedVisual", org.telegram.ui.Components.BackupImageView.class));

        // R4 D1: Bottom padding clears sticky Your Rank bar + navigationBarHeight + dp(20)
        int stickyMeasured = 180;
        int navH = 48;
        int padVisible = EveLeaderboardFragment.computeLeaderboardBottomPaddingPx(View.VISIBLE, stickyMeasured, navH);
        assertTrue("Bottom padding must exceed sticky bar height + nav height",
                padVisible >= stickyMeasured + navH + org.telegram.messenger.AndroidUtilities.dp(20));
        int padPreLayout = EveLeaderboardFragment.computeLeaderboardBottomPaddingPx(View.VISIBLE, 0, navH);
        assertTrue("Pre-layout fallback must clear dp(84) + nav + dp(20)",
                padPreLayout >= org.telegram.messenger.AndroidUtilities.dp(84) + navH + org.telegram.messenger.AndroidUtilities.dp(20));

        // R4 D1 & D2: Synthetic preview leaderboard configures clipToPadding(false), bottom padding, and clickable heroBox
        EveLeaderboardFragment previewLb = EveLeaderboardFragment.createSyntheticPreview(
                EveExamModels.LeaderboardTheme.EMPTY, true, "Mock Test");
        previewLb.createSimpleActionBar(ApplicationProvider.getApplicationContext());
        android.view.View lbRoot = previewLb.createView(ApplicationProvider.getApplicationContext());
        assertNotNull(lbRoot);
        java.lang.reflect.Field lvField = EveLeaderboardFragment.class.getDeclaredField("listView");
        lvField.setAccessible(true);
        org.telegram.ui.Components.RecyclerListView lbList =
                (org.telegram.ui.Components.RecyclerListView) lvField.get(previewLb);
        assertFalse("Leaderboard listView must disable clipToPadding", lbList.getClipToPadding());
        assertTrue("Leaderboard listView bottom padding must clear sticky bar",
                lbList.getPaddingBottom() >= org.telegram.messenger.AndroidUtilities.dp(104));
        previewLb.onFragmentDestroy();
    }

    @Test
    public void csvExportDirectory_matchesFileProviderCachePath() {
        Context ctx = ApplicationProvider.getApplicationContext();
        java.io.File exportDir = org.telegram.ui.eve.admin.EveAdminUiChrome.getCsvExportDir(ctx);
        java.io.File expectedCacheRoot = new java.io.File(ctx.getFilesDir(), "cache");
        assertEquals(new java.io.File(expectedCacheRoot, "exports"), exportDir);
        assertEquals(expectedCacheRoot, exportDir.getParentFile());
    }

    @Test
    public void animatedEmojiHelper_cachesTokensWithoutSharingMutableSpans() {
        Context ctx = ApplicationProvider.getApplicationContext();
        assertTrue(EveAnimatedEmojiHelper.createEmojiTextView(ctx)
                instanceof org.telegram.ui.Components.AnimatedEmojiSpan.TextViewEmojis);

        String markup = "[tg_emoji:5368324170671202286:\uD83D\uDD25] 1st grade";
        android.text.SpannableStringBuilder first = EveAnimatedEmojiHelper.decode(markup, null, true);
        android.text.SpannableStringBuilder second = EveAnimatedEmojiHelper.decode(markup, null, true);

        org.telegram.ui.Components.AnimatedEmojiSpan[] firstSpans = first.getSpans(
                0, first.length(), org.telegram.ui.Components.AnimatedEmojiSpan.class);
        org.telegram.ui.Components.AnimatedEmojiSpan[] secondSpans = second.getSpans(
                0, second.length(), org.telegram.ui.Components.AnimatedEmojiSpan.class);

        assertEquals(1, firstSpans.length);
        assertEquals(1, secondSpans.length);
        assertEquals(5368324170671202286L, firstSpans[0].getDocumentId());
        assertFalse("Cached token decode must instantiate fresh AnimatedEmojiSpan per View",
                firstSpans[0] == secondSpans[0]);
        assertEquals("Pure ASCII Label", EveAnimatedEmojiHelper.decode("Pure ASCII Label", null, true).toString());
        assertEquals("Pure ASCII Label", EveAnimatedEmojiHelper.stripMarkupToPlainText("Pure ASCII Label"));
    }

    @Test
    public void examChatRowCell_payloadEqualityAndFactoryContentsEquals() {
        org.telegram.ui.eve.exams.EveExamChatRowCell.Payload p1 =
                new org.telegram.ui.eve.exams.EveExamChatRowCell.Payload(
                        "ex-1", "SSC CGL", "10 tests", "", "📘", 0xff112233, "NEW", 1);
        org.telegram.ui.eve.exams.EveExamChatRowCell.Payload p2 =
                new org.telegram.ui.eve.exams.EveExamChatRowCell.Payload(
                        "ex-1", "SSC CGL", "10 tests", "", "📘", 0xff112233, "NEW", 1);
        org.telegram.ui.eve.exams.EveExamChatRowCell.Payload pDiff =
                new org.telegram.ui.eve.exams.EveExamChatRowCell.Payload(
                        "ex-2", "SSC CGL", "10 tests", "", "📘", 0xff112233, "NEW", 1);

        assertEquals(p1, p2);
        assertEquals(p1.hashCode(), p2.hashCode());
        assertFalse(p1.equals(pDiff));

        org.telegram.ui.Components.UItem item1 = org.telegram.ui.eve.exams.EveExamChatRowCell.Factory.of(1, null, p1);
        org.telegram.ui.Components.UItem item2 = org.telegram.ui.eve.exams.EveExamChatRowCell.Factory.of(1, null, p2);
        org.telegram.ui.Components.UItem itemDiff = org.telegram.ui.eve.exams.EveExamChatRowCell.Factory.of(1, null, pDiff);

        org.telegram.ui.eve.exams.EveExamChatRowCell.Factory factory =
                new org.telegram.ui.eve.exams.EveExamChatRowCell.Factory();
        assertTrue(factory.contentsEquals(item1, item2));
        assertFalse(factory.contentsEquals(item1, itemDiff));
    }

    @Test
    public void bilingualTests_defaultToHindiUnlessExplicitlyChosenForAttempt() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        org.telegram.messenger.ApplicationLoader.applicationContext = context;
        EveExamRepository repo = EveExamRepository.getInstance();
        String attemptKey = "ex-bi-def__t1";
        repo.clearAttemptLanguage(attemptKey);
        repo.setPreferredTestLanguage("english"); // global legacy choice must not override fresh bilingual attempt

        EveExamModels.ExamSummary bilingualExam = new EveExamModels.ExamSummary(
                "ex-bi-def", "RPSC 1st Grade", 180, "Teaching", 150, "Mock 1", "1/3", "", "live",
                0L, 1, "Mock 1", 0);
        assertTrue(bilingualExam.isBilingual());
        assertEquals("hindi", repo.resolveInitialLanguageForExam(bilingualExam, attemptKey));
        assertTrue(EveTestPlayerFragment.resolveDefaultPreferHindi(bilingualExam, attemptKey));

        // Explicit 1-tap choice for this attempt is respected
        repo.setAttemptLanguage(attemptKey, "english");
        assertEquals("english", repo.resolveInitialLanguageForExam(bilingualExam, attemptKey));
        assertFalse(EveTestPlayerFragment.resolveDefaultPreferHindi(bilingualExam, attemptKey));

        // Clearing on submit restores Hindi default for next retake
        repo.clearAttemptLanguage(attemptKey);
        assertTrue(EveTestPlayerFragment.resolveDefaultPreferHindi(bilingualExam, attemptKey));

        // English-only exam stays English when unset
        EveExamModels.ExamSummary englishExam = new EveExamModels.ExamSummary(
                "ex-en", "Banking English", 30, "Banking", 30, "Mock 1", "0.25", "", "live",
                0L, 1, "Mock 1", 0, false, "", "", -1, "", "", null, 1, "english");
        assertEquals("english", repo.resolveInitialLanguageForExam(englishExam, "ex-en__t1"));
        assertFalse(EveTestPlayerFragment.resolveDefaultPreferHindi(englishExam, "ex-en__t1"));
    }

    @Test
    public void chatAvatarContainer_normalChannelOnDrawSetsImageCoordsWithoutSkippingSuperDraw() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        org.telegram.messenger.ApplicationLoader.applicationContext = context;
        org.telegram.messenger.ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        org.telegram.ui.Components.ChatAvatarContainer container =
                new org.telegram.ui.Components.ChatAvatarContainer(context, null, false);
        container.allowDrawStories = true;
        org.telegram.ui.Components.BackupImageView avatarView = container.getAvatarImageView();
        assertNotNull(avatarView);
        avatarView.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(84, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(84, android.view.View.MeasureSpec.EXACTLY));
        avatarView.layout(0, 0, 84, 84);

        android.graphics.Canvas canvas = new android.graphics.Canvas(
                android.graphics.Bitmap.createBitmap(84, 84, android.graphics.Bitmap.Config.ARGB_8888));
        avatarView.draw(canvas);
        assertTrue("Normal channel/group avatar ImageReceiver must have non-zero draw bounds after onDraw",
                avatarView.getImageReceiver().getImageWidth() > 0
                        && avatarView.getImageReceiver().getImageHeight() > 0);
    }

    @Test
    public void examInfoBottomSheet_formatsDynamicFieldsAndHidesOptionalRowsWhenEmpty() {
        EveExamModels.ExamSummary freeExam = new EveExamModels.ExamSummary(
                "ex-min", "SSC CGL", 60, "SSC", 10, "Mock 1", "0.25", "", "live", 0L, 4, "Should not show", 0);
        assertEquals("SSC \u2022 Free for All",
                org.telegram.ui.eve.exams.EveExamTestsFragment.formatExamInfoHeaderSubtitle(freeExam));
        assertEquals("+1 Correct \u2022 -0.25 Negative",
                org.telegram.ui.eve.exams.EveExamTestsFragment.formatExamInfoMarkingScheme(freeExam));

        java.util.List<org.telegram.ui.eve.exams.EveExamTestsFragment.ExamInfoRow> minRows =
                org.telegram.ui.eve.exams.EveExamTestsFragment.buildExamInfoRows(freeExam, Collections.emptyList());
        assertTrue(minRows.stream().anyMatch(r -> "Duration".equals(r.label) && "60 min".equals(r.value)));
        assertTrue(minRows.stream().anyMatch(r -> "Questions & Marks".equals(r.label) && "10 Questions \u2022 10 Marks".equals(r.value)));
        assertTrue(minRows.stream().anyMatch(r -> "Marking Scheme".equals(r.label) && "+1 Correct \u2022 -0.25 Negative".equals(r.value)));
        assertTrue(minRows.stream().anyMatch(r -> "Live Tests".equals(r.label) && "4".equals(r.value)));
        assertFalse("Category must not be duplicated as a separate row", minRows.stream().anyMatch(r -> "Category".equals(r.label)));
        assertFalse("Latest Test clutter must be removed", minRows.stream().anyMatch(r -> r.label.contains("Latest Test")));
        assertFalse(minRows.stream().anyMatch(r -> r.label.contains("OMR 5th Option")));
        assertFalse(minRows.stream().anyMatch(r -> "Target Exam Date".equals(r.label)));

        EveExamModels.ExamSummary noNegRich = new EveExamModels.ExamSummary(
                "ex-ras", "RAS", 180, "Teaching", 150, "Mock 1", "0", "", "live", 0L, 2, "Test 2", 0,
                false, "", "", -1, "", "", null, 1, "bilingual",
                2, 0, "first_n_free", 2, "2026-12-30", true, true, true, true,
                "manual", 2024, null, 30, 300.0, 2.0, true, "1/3", 10.0, 10);
        assertEquals("Teaching \u2022 First 2 Free",
                org.telegram.ui.eve.exams.EveExamTestsFragment.formatExamInfoHeaderSubtitle(noNegRich));
        assertEquals("+2 Correct \u2022 No Negative Marking",
                org.telegram.ui.eve.exams.EveExamTestsFragment.formatExamInfoMarkingScheme(noNegRich));
        java.util.List<org.telegram.ui.eve.exams.EveExamTestsFragment.ExamInfoRow> richRows =
                org.telegram.ui.eve.exams.EveExamTestsFragment.buildExamInfoRows(noNegRich, Collections.emptyList());
        assertTrue(richRows.stream().anyMatch(r -> "Duration".equals(r.label) && "180 min (+10 min Option E)".equals(r.value)));
        assertTrue(richRows.stream().anyMatch(r -> r.label.contains("OMR 5th Option")));
        assertTrue(richRows.stream().anyMatch(r -> "Target Exam Date".equals(r.label) && "2026-12-30".equals(r.value)));

        // Sub-exam parent override matches EveSubExamsFragment parity
        java.util.List<org.telegram.ui.eve.exams.EveExamTestsFragment.ExamInfoRow> parentRows =
                org.telegram.ui.eve.exams.EveExamTestsFragment.buildExamInfoRows(noNegRich, null, 4);
        assertTrue(parentRows.stream().anyMatch(r -> "Sub-Exams".equals(r.label) && "4".equals(r.value)));
        assertFalse(parentRows.stream().anyMatch(r -> "Live Tests".equals(r.label)));
    }

    @Test
    public void pdfViewer_clipsViewportBelowHeaderAndKeepsZeroHorizontalListPadding() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        org.telegram.ui.eve.exams.EveInAppPdfViewerFragment viewer =
                org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.forRemoteSyllabus(
                        "ex-1", "RAS", "/api/exams/ex-1/syllabus?k=tg%3A1%3AA", "ras.pdf");
        java.lang.reflect.Field sabField = org.telegram.ui.ActionBar.BaseFragment.class.getDeclaredField("simpleActionBar");
        sabField.setAccessible(true);
        sabField.set(viewer, viewer.createSimpleActionBar(context));
        View root = viewer.createView(context);
        try {
            assertTrue(root instanceof android.widget.FrameLayout);
            android.widget.FrameLayout frame = (android.widget.FrameLayout) root;

            java.lang.reflect.Method shouldDefault = org.telegram.ui.ActionBar.BaseFragment.class
                    .getDeclaredMethod("shouldApplyDefaultSimpleGlassListParams");
            shouldDefault.setAccessible(true);
            assertFalse("PDF viewer must manage its own list insets",
                    (Boolean) shouldDefault.invoke(viewer));

            java.lang.reflect.Method useFade = org.telegram.ui.ActionBar.BaseFragment.class
                    .getDeclaredMethod("useFadeDrawableForActionBar");
            useFade.setAccessible(true);
            assertFalse((Boolean) useFade.invoke(viewer));

            java.lang.reflect.Method drawNav = org.telegram.ui.ActionBar.BaseFragment.class
                    .getDeclaredMethod("drawEdgeNavigationBar");
            drawNav.setAccessible(true);
            assertFalse((Boolean) drawNav.invoke(viewer));

            java.lang.reflect.Field zoomField = org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.class
                    .getDeclaredField("zoomContainer");
            zoomField.setAccessible(true);
            View zoomContainer = (View) zoomField.get(viewer);
            android.widget.FrameLayout.LayoutParams zlp =
                    (android.widget.FrameLayout.LayoutParams) zoomContainer.getLayoutParams();
            assertTrue("zoomContainer must start strictly below header so zoomed pages never bleed behind title",
                    zlp.topMargin >= org.telegram.ui.ActionBar.ActionBar.getCurrentActionBarHeight());

            java.lang.reflect.Field scrimField = org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.class
                    .getDeclaredField("headerScrimView");
            scrimField.setAccessible(true);
            View scrimView = (View) scrimField.get(viewer);
            assertNotNull(scrimView);
            assertTrue("headerScrimView must sit below simpleActionBar",
                    frame.indexOfChild(scrimView) >= 0
                            && frame.indexOfChild(viewer.getSimpleActionBar()) > frame.indexOfChild(scrimView));

            java.lang.reflect.Field listField = org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.class
                    .getDeclaredField("listView");
            listField.setAccessible(true);
            org.telegram.ui.Components.RecyclerListView lv =
                    (org.telegram.ui.Components.RecyclerListView) listField.get(viewer);
            assertEquals(0, lv.getPaddingLeft());
            assertEquals(0, lv.getPaddingRight());
        } finally {
            viewer.onFragmentDestroy();
        }
    }
}
