package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit tests for T3 {@link EveErrorReporter} deduplication, rate-limiting, and PII redaction.
 */
@RunWith(JUnit4.class)
public class EveErrorReporterTest {

    @Before
    public void setUp() {
        EveErrorReporter.resetForTest();
    }

    @Test
    public void redactSensitiveData_scrubsTokensEmailsAndPhones() {
        String raw = "Bearer eyJhbGciOi.abc.def password=mySecret123 owner@example.com +919876543210";
        String scrubbed = EveErrorReporter.redactSensitiveData(raw);

        assertFalse(scrubbed.contains("eyJhbGciOi"));
        assertFalse(scrubbed.contains("mySecret123"));
        assertFalse(scrubbed.contains("owner@example.com"));
        assertFalse(scrubbed.contains("9876543210"));
        assertTrue(scrubbed.contains("[REDACTED]"));
        assertTrue(scrubbed.contains("[REDACTED_EMAIL]"));
        assertTrue(scrubbed.contains("[REDACTED_PHONE]"));
    }

    @Test
    public void shouldSend_dedupesWithinWindowAndCapsSessionReports() {
        assertTrue(EveErrorReporter.shouldSend("sig-1", 100_000L));
        assertFalse("Duplicate within 60s window must be suppressed",
                EveErrorReporter.shouldSend("sig-1", 120_000L));
        assertTrue("Same signature after 60s window should be accepted",
                EveErrorReporter.shouldSend("sig-1", 165_000L));

        EveErrorReporter.resetForTest();
        for (int i = 0; i < 12; i++) {
            assertTrue(EveErrorReporter.shouldSend("sig-" + i, 100_000L + i));
        }
        assertFalse("13th distinct report in same session must be rate-limited",
                EveErrorReporter.shouldSend("sig-12", 100_050L));
    }

    @Test
    public void report_dispatchesSanitizedCrashPayloadAsynchronously() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> sentPayload = new AtomicReference<>();
        EveErrorReporter.setTransportForTest((token, jsonPayload) -> {
            sentPayload.set(jsonPayload);
            latch.countDown();
        });

        IllegalStateException cause = new IllegalStateException("Bearer secret-jwt failed for admin@example.com");
        EveErrorReporter.report("EveAdminExamsFragment", "loadCatalog failed for admin@example.com", cause);

        assertTrue(latch.await(3, TimeUnit.SECONDS));
        JSONObject parsed = new JSONObject(sentPayload.get());
        assertEquals("java.lang.IllegalStateException", parsed.getString("exception_class"));
        assertEquals("non_fatal_admin_report", parsed.getString("anr_or_exit_reason"));
        String msg = parsed.getString("message");
        assertTrue(msg.contains("[EveAdminExamsFragment]"));
        assertFalse(msg.contains("admin@example.com"));
        assertTrue(msg.contains("[REDACTED_EMAIL]"));
        assertEquals(1, EveErrorReporter.getReportedCountForTest());
    }

    @Test
    public void reportAsyncFailure_suppressesTransient404_401_andOffline_butEscalates5xx() throws Exception {
        CountDownLatch latch5xx = new CountDownLatch(1);
        AtomicReference<String> sentPayload = new AtomicReference<>();
        EveErrorReporter.setTransportForTest((token, jsonPayload) -> {
            sentPayload.set(jsonPayload);
            latch5xx.countDown();
        });

        EveErrorReporter.reportAsyncFailure("EveAdminContentEditorFragment", "loadAppContent", "Not found", 404);
        EveErrorReporter.reportAsyncFailure("EveAdminIncidentsBoardFragment", "reload", "Unauthorized", 401);
        EveErrorReporter.reportAsyncFailure("EveAdminModerationInboxFragment", "reload", "Offline", 0);
        EveErrorReporter.reportAsyncFailure("EveAdminRepository", "repoRequest", "Forbidden", 403);
        EveErrorReporter.reportAsyncFailure("EveAdminRepository", "/api/exams", "Bad gateway", 502);
        EveErrorReporter.reportAsyncFailure("EveAdminRepository", "/api/exams", "Service unavailable", 503);
        EveErrorReporter.reportAsyncFailure("EveAdminRepository", "/api/exams", "Gateway timeout", 504);
        assertTrue(EveErrorReporter.shouldSuppressRemoteReportForStatus(502));
        assertTrue(EveErrorReporter.shouldSuppressRemoteReportForStatus(503));
        assertTrue(EveErrorReporter.shouldSuppressRemoteReportForStatus(504));
        assertFalse(EveErrorReporter.shouldSuppressRemoteReportForStatus(500));
        assertEquals("Expected 4xx/0 and transient 502/503/504 failures must stay local without remote NonFatalError spam",
                0, EveErrorReporter.getReportedCountForTest());

        EveErrorReporter.reportAsyncFailure("EveAdminIncidentsBoardFragment", "reload", "D1 failure", 500);
        assertTrue("500 server errors must still escalate to remote crash reporter",
                latch5xx.await(3, TimeUnit.SECONDS));
        assertEquals(1, EveErrorReporter.getReportedCountForTest());
        assertTrue(sentPayload.get().contains("http=500"));
    }

    @Test
    public void adminRepoCore_formatsActionableOperationContextInsteadOfGenericRepoRequest() {
        EveBackendClient.BackendException be = new EveBackendClient.BackendException(
                500,
                "/api/admin/exams/ex1/topics?limit=50",
                "D1_QUERY_FAILED",
                EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR,
                "D1 timeout");
        String ctx = EveAdminRepoCore.formatBackendErrorContext(be);
        assertEquals("/api/admin/exams/ex1/topics (D1_QUERY_FAILED)", ctx);
        assertFalse(ctx.contains("limit=50"));
        assertEquals("adminApi", EveAdminRepoCore.formatBackendErrorContext(null));
    }

    @Test
    public void report_suppressesMaintenanceMode503WithoutRemoteDispatch() {
        AtomicReference<String> sentPayload = new AtomicReference<>();
        EveErrorReporter.setTransportForTest((token, jsonPayload) -> sentPayload.set(jsonPayload));

        EveBackendClient.BackendException maintenanceEx = new EveBackendClient.BackendException(
                503,
                "/api/exams",
                "MAINTENANCE_MODE",
                EveBackendClient.ErrorKind.MAINTENANCE_MODE,
                "Scheduled maintenance in progress");

        assertTrue(EveErrorReporter.isExpectedTransientBackendFailure(maintenanceEx));
        EveErrorReporter.report("EveExamRepository", "fetchExams failed", maintenanceEx);
        EveErrorReporter.reportAsyncFailure("EveAdminControlCenterActivity", "sync", "MAINTENANCE_MODE active", 503);

        assertEquals("503 MAINTENANCE_MODE must never send remote crash reports",
                0, EveErrorReporter.getReportedCountForTest());
        assertEquals(null, sentPayload.get());
    }
}
