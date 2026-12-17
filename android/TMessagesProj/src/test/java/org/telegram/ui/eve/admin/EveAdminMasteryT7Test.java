package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * T7 regression tests for T4 domain-split admin repositories/dialogs and T6 admin features.
 */
@RunWith(JUnit4.class)
public class EveAdminMasteryT7Test {

    @Test
    public void t4_splitRepositoriesAndCompatibilityFacadeWorkCleanly() {
        EveBackendClient client = new EveBackendClient(
                "https://eve-backend.anyqueairdrop.workers.dev",
                (method, url, token, body) -> new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{}}")
        );
        EveAdminRepository repo = new EveAdminRepository(client);
        assertNotNull(repo.exams);
        assertNotNull(repo.students);
        assertNotNull(repo.revenue);
        assertNotNull(repo.content);
        assertNotNull(repo.system);

        EveAdminDialogs.BulkImportParseResult res = EveAdminDialogs.parseBulkQuestionsInput(
                "[{\"questionText\":\"2+2?\",\"optionA\":\"3\",\"optionB\":\"4\",\"optionC\":\"5\",\"optionD\":\"6\",\"correctAnswer\":\"B\"}]",
                "ex-1");
        assertEquals("JSON", res.format);
        assertEquals(1, res.validQuestions.length());
        assertEquals(0, res.errors.size());
    }

    @Test
    public void t6_globalSearch_hitsSearchRouteAndParsesAllBuckets() throws Exception {
        List<String> urls = new ArrayList<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            urls.add(method + " " + url);
            return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                    + "\"query\":\"SSC\","
                    + "\"students\":[{\"uid\":\"u-1\",\"displayName\":\"Aarav\",\"email\":\"aarav@example.com\",\"category\":\"SSC\"}],"
                    + "\"exams\":[{\"id\":\"ex-1\",\"examName\":\"SSC CGL\",\"category\":\"SSC\",\"publishMode\":\"live\"}],"
                    + "\"generatedTests\":[{\"id\":\"gt-1\",\"examId\":\"ex-1\",\"title\":\"SSC Mock 1\",\"status\":\"paused\",\"questionCount\":25}],"
                    + "\"questions\":[{\"id\":\"q-1\",\"examId\":\"ex-1\",\"questionText\":\"Capital of India?\",\"topic\":\"GK\"}],"
                    + "\"broadcasts\":[{\"id\":\"bc-1\",\"title\":\"SSC Schedule\",\"message\":\"Live at 9 AM\",\"status\":\"scheduled\",\"scheduledAt\":1890000000000}]"
                    + "}}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);
        EveAdminModels.GlobalSearchResult result = repo.globalAdminSearch("admin-jwt", "SSC");

        assertEquals("GET https://eve-backend.anyqueairdrop.workers.dev/api/admin/search?q=SSC&limit=10", urls.get(0));
        assertEquals("SSC", result.query);
        assertEquals(1, result.students.size());
        assertEquals(1, result.exams.size());
        assertEquals("SSC CGL", result.exams.get(0).examName);
        assertEquals(1, result.generatedTests.size());
        assertEquals("SSC Mock 1", result.generatedTests.get(0).title);
        assertEquals(1, result.questions.size());
        assertEquals("Capital of India?", result.questions.get(0).questionText);
        assertEquals(1, result.broadcasts.size());
        assertTrue(result.broadcasts.get(0).isScheduled());
        assertFalse(result.broadcasts.get(0).isCancelled());
    }

    @Test
    public void t6_bulkActionsAndResetAttemptLock_hitExpectedWorkerEndpoints() throws Exception {
        List<String> calls = new ArrayList<>();
        Map<String, String> payloads = new HashMap<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            String key = method + " " + url;
            calls.add(key);
            payloads.put(key, body != null ? body : "");
            if (url.endsWith("/api/admin/users/bulk-status")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"updatedCount\":2}}");
            }
            if (url.endsWith("/reset-attempt-lock")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"userId\":\"u-1\",\"resetAt\":1730000000000}}");
            }
            return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"count\":2}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);

        int deletedQs = repo.bulkDeleteQuestions("admin-jwt", Arrays.asList("q-1", "q-2"));
        assertEquals(2, deletedQs);
        JSONObject qBody = new JSONObject(payloads.get("POST https://eve-backend.anyqueairdrop.workers.dev/api/questions/bulk-delete"));
        assertEquals(2, qBody.getJSONArray("ids").length());

        int updatedUsers = repo.bulkSetStudentsDisabled("admin-jwt", Arrays.asList("u-1", "u-2"), true);
        assertEquals(2, updatedUsers);
        JSONObject uBody = new JSONObject(payloads.get("POST https://eve-backend.anyqueairdrop.workers.dev/api/admin/users/bulk-status"));
        assertTrue(uBody.getBoolean("disabled"));
        assertEquals(2, uBody.getJSONArray("ids").length());

        int deletedReports = repo.bulkDeleteReports("admin-jwt", Arrays.asList("r-1", "r-2"));
        assertEquals(2, deletedReports);
        assertTrue(calls.contains("POST https://eve-backend.anyqueairdrop.workers.dev/api/admin/reports/bulk-delete"));

        JSONObject resetData = repo.resetStudentAttemptLock("admin-jwt", "u-1", "ex-1");
        assertNotNull(resetData);
        assertEquals("u-1", resetData.getString("userId"));
        JSONObject lockBody = new JSONObject(payloads.get("POST https://eve-backend.anyqueairdrop.workers.dev/api/admin/users/u-1/reset-attempt-lock"));
        assertEquals("ex-1", lockBody.getString("examId"));
    }

    @Test
    public void t6_reviewQueue_scheduledBroadcasts_moderation_incidents_and_csvExport() throws Exception {
        List<String> calls = new ArrayList<>();
        Map<String, String> payloads = new HashMap<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            String key = method + " " + url;
            calls.add(key);
            payloads.put(key, body != null ? body : "");
            if (url.contains("/api/admin/moderation/inbox")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":[{"
                        + "\"id\":\"rep-1\",\"kind\":\"report\",\"status\":\"in_review\","
                        + "\"title\":\"Option B wrong\",\"snippet\":\"Check Q4\",\"reason\":\"Wrong Answer\","
                        + "\"studentEmail\":\"s@example.com\",\"questionId\":\"q-4\",\"examId\":\"ex-1\",\"examName\":\"SSC\""
                        + "},{"
                        + "\"id\":\"fb-1\",\"kind\":\"feedback\",\"status\":\"resolved\","
                        + "\"title\":\"Dark mode issue\",\"snippet\":\"Fixed palette\",\"adminReply\":\"Updated\""
                        + "}]}");
            }
            if (url.endsWith("/api/admin/system/incidents-board")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"openCrashesCount\":3,"
                        + "\"topCrashes\":[],"
                        + "\"apiUsage\":{\"geminiCalls\":42,\"geminiSuccessfulCalls\":40,\"geminiFailedCalls\":2,\"yearMonth\":\"2026-11\"},"
                        + "\"cronStatus\":{\"lastRunAt\":1730000000000,\"lastStatus\":\"ok\",\"lastMessage\":\"Healthy\",\"autoGenExamsCount\":4,\"pendingScheduledBroadcasts\":1,\"staleLeasesCount\":0},"
                        + "\"generationErrors\":[{\"examId\":\"ex-1\",\"examName\":\"SSC\",\"category\":\"SSC\",\"status\":\"failed\",\"error\":\"Quota 429\",\"timestamp\":1730000000000}],"
                        + "\"failedJobs\":[{\"id\":\"job-1\",\"exam_id\":\"ex-1\",\"status\":\"failed\",\"retryable\":1,\"error_category\":\"rate_limit\",\"started_at\":1730000000000}]"
                        + "}}");
            }
            if (url.contains("/api/admin/export/csv")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"type\":\"students\",\"filename\":\"eve_students.csv\","
                        + "\"csv\":\"uid,name\\nu-1,Aarav\",\"rowCount\":1}}");
            }
            return new EveBackendClient.HttpResponse(200, "{\"success\":true}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);

        // Generated Test Review Queue: approve
        repo.updateGeneratedTestStatus("admin-jwt", "gt-1", "approved");
        assertTrue(payloads.get("PUT https://eve-backend.anyqueairdrop.workers.dev/api/generated-tests/gt-1/status").contains("approved"));

        // Scheduled Broadcasts: send scheduled, edit, cancel, parse states
        long futureMs = 1890000000000L;
        repo.sendBroadcast("admin-jwt", "Exam Alert", "Tomorrow 8AM", "", "", 0, "", futureMs);
        JSONObject schedBody = new JSONObject(payloads.get("POST https://eve-backend.anyqueairdrop.workers.dev/api/broadcasts"));
        assertEquals(futureMs, schedBody.getLong("scheduledAt"));

        repo.updateScheduledBroadcast("admin-jwt", "bc-1", "Updated Title", "Updated Msg", futureMs + 60_000L);
        assertTrue(calls.contains("PUT https://eve-backend.anyqueairdrop.workers.dev/api/broadcasts/bc-1"));

        repo.cancelScheduledBroadcast("admin-jwt", "bc-1");
        assertTrue(calls.contains("POST https://eve-backend.anyqueairdrop.workers.dev/api/broadcasts/bc-1/cancel"));

        List<EveAdminModels.BroadcastItem> parsedBroadcasts = EveAdminModels.BroadcastItem.parseList(new JSONArray("["
                + "{\"id\":\"b1\",\"title\":\"T\",\"message\":\"M\",\"status\":\"scheduled\",\"scheduledAt\":1890000000000},"
                + "{\"id\":\"b2\",\"title\":\"T2\",\"message\":\"M2\",\"status\":\"cancelled\"}"
                + "]"));
        assertTrue(parsedBroadcasts.get(0).isScheduled());
        assertTrue(parsedBroadcasts.get(1).isCancelled());

        // Moderation Inbox
        List<EveAdminModels.ModerationInboxItem> inbox = repo.fetchModerationInbox("admin-jwt", "all", "all");
        assertEquals(2, inbox.size());
        assertTrue(inbox.get(0).isReport());
        assertFalse(inbox.get(1).isReport());
        repo.updateModerationItem("admin-jwt", "feedback", "fb-1", "resolved", "Fixed in latest build");
        assertTrue(calls.contains("PUT https://eve-backend.anyqueairdrop.workers.dev/api/admin/moderation/feedback/fb-1"));

        // Incidents Board
        EveAdminModels.IncidentsBoardData board = repo.fetchIncidentsBoard("admin-jwt");
        assertEquals(3, board.openCrashesCount);
        assertEquals(42, board.apiCalls);
        assertEquals(40, board.apiSuccessCalls);
        assertEquals(2, board.apiFailedCalls);
        assertEquals("2026-11", board.apiYearMonth);
        assertEquals("ok", board.cronLastStatus);
        assertEquals(1, board.pendingScheduledBroadcasts);
        assertEquals(1, board.generationErrors.size());
        assertEquals("Quota 429", board.generationErrors.get(0).error);
        assertEquals(1, board.failedJobs.size());

        // CSV Export
        EveAdminModels.CsvExportBundle csv = repo.exportCsv("admin-jwt", "students");
        assertEquals("students", csv.type);
        assertEquals("eve_students.csv", csv.filename);
        assertEquals(1, csv.rowCount);
        assertTrue(csv.csv.contains("Aarav"));

        // Export right gating check
        EveAdminModels.AdminProfile me = new EveAdminModels.AdminProfile(
                "sub@example.com", false, "Mod", Collections.singleton(EveAdminModels.RIGHT_EXPORT_DATA));
        assertTrue(EveAdminConfig.hasRight(me, EveAdminModels.RIGHT_EXPORT_DATA));
        assertFalse(EveAdminConfig.hasRight(me, EveAdminModels.RIGHT_MANAGE_PREMIUM));
    }

    @Test
    public void batch1_appConfigDefaultsToDraft_parsesAllExtendedFields_and_telegramUsernameValidation() throws Exception {
        EveAdminModels.AppConfigModel fallback = EveAdminModels.AppConfigModel.fromJson(null);
        assertEquals("draft", fallback.defaultPublishMode);
        assertEquals("info", fallback.maintenanceBannerType);
        assertEquals("minimal_bold", fallback.maintenanceTimerStyle);
        assertTrue(fallback.maintenanceAdminBypass);
        assertEquals("gemini", fallback.aiProvider);
        assertEquals("", fallback.aiModel);
        assertEquals("medium", fallback.aiThinkingLevel);
        assertEquals(45000, fallback.aiTimeoutMs);

        JSONObject adminJson = new JSONObject("{"
                + "\"minSupportedVersionCode\":12,"
                + "\"latestVersionCode\":18,"
                + "\"updateUrl\":\"https://eve.example.com/update\","
                + "\"updateMessage\":\"Important fixes\","
                + "\"maintenanceMode\":true,"
                + "\"maintenanceMessage\":\"Back soon\","
                + "\"maintenanceEta\":\"30 mins\","
                + "\"maintenanceBannerType\":\"warning\","
                + "\"maintenanceTimerStyle\":\"split_columns\","
                + "\"maintenanceAdminBypass\":false,"
                + "\"defaultPublishMode\":\"live\","
                + "\"officialTelegramChannelUsername\":\"eve_channel\","
                + "\"officialTelegramSupportUsername\":\"eve_help\","
                + "\"aiProvider\":\"gemini\","
                + "\"aiModel\":\"gemini-3.8-flash\","
                + "\"aiThinkingLevel\":\"minimal\","
                + "\"aiTimeoutMs\":60000,"
                + "\"configuredSecrets\":{\"gemini\":true},"
                + "\"updatedBy\":\"owner@eve.app\","
                + "\"updatedAt\":1730000000000"
                + "}");
        EveAdminModels.AppConfigModel parsed = EveAdminModels.AppConfigModel.fromJson(adminJson);
        assertEquals(12, parsed.minSupportedVersionCode);
        assertEquals(18, parsed.latestVersionCode);
        assertEquals("https://eve.example.com/update", parsed.updateUrl);
        assertEquals("30 mins", parsed.maintenanceEta);
        assertEquals("warning", parsed.maintenanceBannerType);
        assertEquals("split_columns", parsed.maintenanceTimerStyle);
        assertFalse(parsed.maintenanceAdminBypass);
        assertEquals("live", parsed.defaultPublishMode);
        assertEquals("gemini", parsed.aiProvider);
        assertEquals("gemini-3.8-flash", parsed.aiModel);
        assertEquals("minimal", parsed.aiThinkingLevel);
        assertEquals("low", EveAdminModels.AppConfigModel.resolveEffectiveThinkingLevel(parsed.aiModel, parsed.aiThinkingLevel));
        assertEquals("minimal", EveAdminModels.AppConfigModel.resolveEffectiveThinkingLevel("gemini-3.6-flash", parsed.aiThinkingLevel));
        assertEquals("low", EveAdminModels.AppConfigModel.resolveEffectiveThinkingLevel("gemini-4-flash", "minimal"));
        assertEquals(60000, parsed.aiTimeoutMs);
        assertTrue(parsed.hasConfiguredSecret("gemini"));
        assertFalse(parsed.hasConfiguredSecret("groq"));
        assertEquals("owner@eve.app", parsed.updatedBy);

        // Legacy non-Gemini config normalizes safely without crashing
        JSONObject legacyJson = new JSONObject("{"
                + "\"aiProvider\":\"openrouter\","
                + "\"aiModel\":\"openrouter/free\","
                + "\"aiThinkingLevel\":\"high\""
                + "}");
        EveAdminModels.AppConfigModel legacyParsed = EveAdminModels.AppConfigModel.fromJson(legacyJson);
        assertEquals("gemini", legacyParsed.aiProvider);
        assertEquals("", legacyParsed.aiModel);
        assertEquals("high", legacyParsed.aiThinkingLevel);

        assertEquals("eve_updates", EveAdminConfigSubScreens.normalizeTelegramUsername(" @eve_updates "));
        assertTrue(EveAdminConfigSubScreens.isValidTelegramUsernameOrEmpty("eve_updates_1"));
        assertFalse(EveAdminConfigSubScreens.isValidTelegramUsernameOrEmpty("1invalid"));
        assertFalse(EveAdminConfigSubScreens.isValidTelegramUsernameOrEmpty("abc"));
    }

    @Test
    public void batch1_studentPerformanceUnitsAndDecliningTrendAreAccurate() {
        List<EveAdminModels.StudentAttemptItem> declineAttempts = Arrays.asList(
                new EveAdminModels.StudentAttemptItem("a1", "ex1", "Mock 1", 0.2, 25, 1, 3, 1000L),
                new EveAdminModels.StudentAttemptItem("a2", "ex1", "Mock 2", 0.0, 25, 0, 2, 2000L)
        );
        EveAdminStudentDetailFragment.PerformanceSummary summary =
                EveAdminStudentDetailFragment.PerformanceSummary.compute(declineAttempts, 2000L);
        assertEquals(2, summary.totalTests);
        assertEquals(6, summary.totalAttemptedQuestions);
        assertEquals(50, summary.totalQuestions);
        assertTrue(summary.progressHeadline.contains("Slight Dip"));
        assertTrue(summary.progressSubtitle.contains("pts"));
    }

    @Test
    public void batch1_premiumTransactionsAndUsersParseHonestSnapshot() throws Exception {
        JSONArray txArr = new JSONArray("[{"
                + "\"orderId\":\"ORD_1\",\"userEmail\":\"s@eve.app\",\"planName\":\"Eve Premium\","
                + "\"amount\":199,\"currency\":\"INR\",\"durationDays\":30,\"isLifetime\":false,"
                + "\"paymentMethod\":\"upi\",\"providerOrderId\":\"po_1\",\"providerPaymentId\":\"pp_1\","
                + "\"status\":\"FAILED\",\"failureReason\":\"Bank declined\",\"createdAt\":1000,\"expiresAt\":2000,\"paidAt\":0"
                + "}]");
        List<EveAdminModels.PaymentTransactionItem> txs = EveAdminModels.PaymentTransactionItem.parseList(txArr);
        assertEquals(1, txs.size());
        assertEquals("FAILED", txs.get(0).status);
        assertEquals("Bank declined", txs.get(0).failureReason);
        assertEquals("pp_1", txs.get(0).providerPaymentId);

        JSONArray subArr = new JSONArray("[{"
                + "\"userId\":\"u1\",\"email\":\"s@eve.app\",\"displayName\":\"Aarav\","
                + "\"planName\":\"Eve Premium\",\"expiresAt\":9999999999999,\"isLifetime\":false,\"status\":\"REVOKED\""
                + "}]");
        List<EveAdminModels.PremiumUserItem> subs = EveAdminModels.PremiumUserItem.parseList(subArr);
        assertEquals(1, subs.size());
        assertFalse(subs.get(0).active);
        assertEquals("REVOKED", subs.get(0).status);
    }

    @Test
    public void mission5_analyticsAndQualityRoutes_hitExactEndpointsAndParseAllPayloads() throws Exception {
        List<String> requests = new ArrayList<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            requests.add(method + " " + url);
            if (url.contains("/api/admin/analytics/weak-topics")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"topics\":["
                        + "{\"topic\":\"Trigonometry\",\"totalAnswers\":12,\"correctCount\":3,\"wrongCount\":8,\"unattemptedCount\":1,\"accuracyPct\":25.0,\"wrongRatePct\":66.7,\"avgTimeSeconds\":14.5}"
                        + "]}}");
            }
            if (url.contains("/api/admin/analytics/funnel")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"totalUsers\":120,\"totalStudents\":100,\"studentsStarted\":80,\"studentsCompleted\":60,\"repeatStudents\":30,"
                        + "\"activeStudents7d\":45,\"activeStudents30d\":70,\"totalSessionsStarted\":90,\"totalCompletedAttempts\":65,\"abandonedSessions\":25,"
                        + "\"activationRatePct\":60.0,\"sessionCompletionRatePct\":72.2,\"repeatAttemptRatePct\":50.0,\"retention7dPct\":45.0,\"retention30dPct\":70.0"
                        + "}}");
            }
            if (url.contains("/api/admin/analytics/question-quality")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"questions\":["
                        + "{\"questionId\":\"q-9\",\"examId\":\"ex-1\",\"examName\":\"SSC CGL\",\"questionNumber\":4,\"questionText\":\"Find x?\",\"topic\":\"Algebra\","
                        + "\"attempts\":20,\"wrongCount\":15,\"unattemptedCount\":2,\"accuracyPct\":15.0,\"errorRatePct\":75.0,\"skipRatePct\":10.0,\"avgTimeSeconds\":3.5,"
                        + "\"reportCount\":2,\"openReportCount\":1,\"flags\":[\"student_flagged\",\"high_error_rate\",\"anomaly_too_fast\"],\"severityScore\":215.0}"
                        + "]}}");
            }
            if (url.contains("/api/admin/analytics/content-gaps")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"totalActiveExams\":10,\"missingSyllabusCount\":2,\"zeroQuestionBankCount\":1,\"failedGenerationCount\":1,\"zeroAttemptsCount\":3,\"pendingReviewTestsCount\":4,"
                        + "\"missingSyllabus\":[{\"id\":\"ex-2\",\"examName\":\"UPSC\",\"category\":\"UPSC\"}],"
                        + "\"zeroQuestionBank\":[{\"id\":\"ex-2\",\"examName\":\"UPSC\",\"category\":\"UPSC\"}],"
                        + "\"failedGeneration\":[{\"id\":\"ex-3\",\"examName\":\"Banking\",\"category\":\"Banking\",\"error\":\"Quota\"}],"
                        + "\"zeroAttempts\":[]"
                        + "}}");
            }
            if (url.contains("/api/admin/analytics/revenue")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"currency\":\"INR\",\"grossRevenueInr\":4950,\"last7dRevenueInr\":990,\"last30dRevenueInr\":2970,"
                        + "\"totalOrders\":55,\"paidOrdersCount\":50,\"failedOrdersCount\":5,\"pendingOrdersCount\":0,\"refundedOrdersCount\":0,"
                        + "\"orderSuccessRatePct\":90.9,\"activeSubscribers\":42,\"lifetimeSubscribers\":10,\"expiringSoon7d\":6"
                        + "}}");
            }
            return new EveBackendClient.HttpResponse(404, "{\"success\":false}");
        });

        EveAdminRepository repo = new EveAdminRepository(client);

        List<EveAdminModels.WeakTopicItem> topics = repo.fetchWeakTopics("jwt", "ex-1");
        assertEquals(1, topics.size());
        assertEquals("Trigonometry", topics.get(0).topic);
        assertEquals(25.0, topics.get(0).accuracyPct, 0.01);
        assertEquals(14.5, topics.get(0).avgTimeSeconds, 0.01);

        EveAdminModels.FunnelAnalyticsData funnel = repo.fetchFunnelAnalytics("jwt");
        assertEquals(100, funnel.totalStudents);
        assertEquals(25, funnel.abandonedSessions);
        assertEquals(72.2, funnel.sessionCompletionRatePct, 0.01);

        List<EveAdminModels.QuestionQualityItem> qual = repo.fetchQuestionQuality("jwt", "ex-1", 25);
        assertEquals(1, qual.size());
        assertEquals("q-9", qual.get(0).questionId);
        assertTrue(qual.get(0).flagsSummary.contains("Flagged"));
        assertTrue(qual.get(0).flagsSummary.contains("High Error"));
        assertTrue(qual.get(0).flagsSummary.contains("Too Fast"));

        EveAdminModels.ContentGapsData gaps = repo.fetchContentGaps("jwt");
        assertEquals(10, gaps.totalActiveExams);
        assertEquals(2, gaps.missingSyllabusCount);
        assertEquals(4, gaps.pendingReviewTestsCount);
        assertEquals("UPSC", gaps.missingSyllabus.get(0).examName);

        EveAdminModels.RevenueAnalyticsData rev = repo.fetchRevenueAnalytics("jwt");
        assertEquals(4950L, rev.grossRevenueInr);
        assertEquals(90.9, rev.orderSuccessRatePct, 0.01);
        assertEquals(42, rev.activeSubscribers);
        assertEquals(6, rev.expiringSoon7d);

        assertTrue(requests.stream().anyMatch(r -> r.equals("GET https://eve-backend.anyqueairdrop.workers.dev/api/admin/analytics/weak-topics?examId=ex-1")));
        assertTrue(requests.stream().anyMatch(r -> r.equals("GET https://eve-backend.anyqueairdrop.workers.dev/api/admin/analytics/funnel")));
        assertTrue(requests.stream().anyMatch(r -> r.equals("GET https://eve-backend.anyqueairdrop.workers.dev/api/admin/analytics/question-quality?limit=25&examId=ex-1")));
        assertTrue(requests.stream().anyMatch(r -> r.equals("GET https://eve-backend.anyqueairdrop.workers.dev/api/admin/analytics/content-gaps")));
        assertTrue(requests.stream().anyMatch(r -> r.equals("GET https://eve-backend.anyqueairdrop.workers.dev/api/admin/analytics/revenue")));
    }

    @Test
    public void mission5_analyticsParsers_handleEmptyAndNullSafely() {
        assertTrue(EveAdminModels.WeakTopicItem.parseList(null).isEmpty());
        assertTrue(EveAdminModels.QuestionQualityItem.parseList(null).isEmpty());
        EveAdminModels.FunnelAnalyticsData emptyFunnel = EveAdminModels.FunnelAnalyticsData.fromJson(null);
        assertEquals(0, emptyFunnel.totalStudents);
        EveAdminModels.ContentGapsData emptyGaps = EveAdminModels.ContentGapsData.fromJson(null);
        assertEquals(0, emptyGaps.missingSyllabusCount);
        EveAdminModels.RevenueAnalyticsData emptyRev = EveAdminModels.RevenueAnalyticsData.fromJson(null);
        assertEquals("INR", emptyRev.currency);
        assertEquals(0L, emptyRev.grossRevenueInr);
    }

    @Test
    public void eveStorage_plainJunit4Env_opensWithout10SecondOpenSyncStall() {
        long startNs = System.nanoTime();
        File probeFile = new File(System.getProperty("java.io.tmpdir", "/tmp"), "eve_junit4_probe.db");
        EveStorage probe = EveStorage.createIsolatedForTest(0, probeFile);
        try {
            probe.saveKvCache("probe_key", "probe_val", true);
            assertNotNull(probe.loadKvCache("probe_key"));
            probe.deleteKvCache("probe_key");
            probe.deleteKvCacheByPrefix("probe_");
            assertTrue(probe.isUsingJvmFallback());
        } finally {
            probe.close();
            if (probeFile.exists()) {
                probeFile.delete();
            }
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue("EveStorage stalled in plain JUnit4 JVM test (" + elapsedMs + "ms)", elapsedMs < 2_000L);
    }
}
