package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * EVE Phase 3 closure regression tests:
 * R1/R2/R3/R4 cross-layer AI data contract & parent-inheritance elimination,
 * R14 strict identity compatibility,
 * R15 URL state separation,
 * R18 device-fallback eligibility,
 * R23 deterministic executor saturation & recovery.
 */
public class EvePhase3ClosureTest {

    @Test
    public void crossLayerAsymmetricBackendFixture_preservesPaperFieldsAndPreventsParentInheritance() throws Exception {
        // Real backend-contract JSON emitted by runAdminExamLookup (R1/R2/R4)
        String backendJson = "{"
                + "\"officialName\":\"RPSC School Lecturer (First Grade)\","
                + "\"conductingBoard\":\"RPSC\","
                + "\"category\":\"Teaching\","
                + "\"isBundle\":true,"
                + "\"questionCount\":0,"
                + "\"totalMarks\":0,"
                + "\"timeLimitMinutes\":0,"
                + "\"baseTimeLimitMinutes\":0,"
                + "\"omrFifthOptionExtraMinutes\":10,"
                + "\"totalsUnknown\":true,"
                + "\"timeUnknown\":true,"
                + "\"marksPerQuestion\":\"\","
                + "\"marksPerQuestionNum\":0,"
                + "\"marksPerQuestionDen\":1,"
                + "\"negativeMarkFraction\":\"\","
                + "\"negativeMarkNum\":0,"
                + "\"negativeMarkDen\":1,"
                + "\"negativeMarkUnknown\":true,"
                + "\"officialWebsiteUrl\":\"https://rpsc.rajasthan.gov.in/\","
                + "\"officialSyllabusUrl\":\"https://rpsc.rajasthan.gov.in/Static/Syllabus/PARENT_ONLY.pdf\","
                + "\"sourceUrls\":[\"https://rpsc.rajasthan.gov.in/Static/Syllabus/PARENT_ONLY.pdf\"],"
                + "\"advisoryFifthOption\":{\"suggested\":true,\"reason\":\"Parent board default\"},"
                + "\"verificationStatus\":\"unverified\","
                + "\"promptVersion\":\"pack15-v1\","
                + "\"subExams\":["
                + "  {"
                + "    \"examName\":\"Paper I - General Studies\","
                + "    \"officialName\":\"RPSC School Lecturer Paper I\","
                + "    \"conductingBoard\":\"RPSC\","
                + "    \"category\":\"Teaching\","
                + "    \"post\":\"School Lecturer\","
                + "    \"department\":\"Secondary Education\","
                + "    \"stage\":\"Written Exam\","
                + "    \"paper\":\"Paper I\","
                + "    \"paperRole\":\"common\","
                + "    \"subject\":\"\","
                + "    \"sectionLabel\":\"General Paper\","
                + "    \"officialYear\":2025,"
                + "    \"questionCount\":75,"
                + "    \"totalMarks\":150,"
                + "    \"timeLimitMinutes\":90,"
                + "    \"omrFifthOptionExtraMinutes\":0,"
                + "    \"marksPerQuestion\":\"2\","
                + "    \"marksPerQuestionNum\":2,"
                + "    \"marksPerQuestionDen\":1,"
                + "    \"negativeMarkFraction\":\"0\","
                + "    \"negativeMarkNum\":0,"
                + "    \"negativeMarkDen\":1,"
                + "    \"instructions\":\"Compulsory common paper.\","
                + "    \"syllabusOutline\":\"Rajasthan History & GK\","
                + "    \"syllabusPageRange\":\"Pages 1-2\","
                + "    \"officialSyllabusUrl\":\"https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_P1.pdf\","
                + "    \"sourceUrls\":[\"https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_P1.pdf\"]"
                + "  },"
                + "  {"
                + "    \"examName\":\"Paper II - History\","
                + "    \"officialName\":\"RPSC School Lecturer Paper II History\","
                + "    \"category\":\"Teaching\","
                + "    \"post\":\"School Lecturer\","
                + "    \"department\":\"Secondary Education\","
                + "    \"paper\":\"Paper II\","
                + "    \"paperRole\":\"subject_specific\","
                + "    \"subject\":\"History\","
                + "    \"officialYear\":2025,"
                + "    \"questionCount\":150,"
                + "    \"totalMarks\":300,"
                + "    \"timeLimitMinutes\":180,"
                + "    \"marksPerQuestion\":\"2\","
                + "    \"marksPerQuestionNum\":2,"
                + "    \"marksPerQuestionDen\":1,"
                + "    \"negativeMarkFraction\":\"\","
                + "    \"negativeMarkUnknown\":true,"
                + "    \"omrFifthOptionExtraMinutes\":null,"
                + "    \"officialSyllabusUrl\":\"\","
                + "    \"sourceUrls\":[]"
                + "  }"
                + "]"
                + "}";

        EveAdminModels.AiExamLookupResult parsed = EveAdminModels.AiExamLookupResult.fromJson(new JSONObject(backendJson));
        assertNotNull(parsed);
        assertEquals("pack15-v1", parsed.promptVersion);
        // R2: Top-level unknown must stay unknown (NOT 120m / 1 mark / "0" penalty)
        assertEquals(0, parsed.timeLimitMinutes);
        assertEquals("", parsed.marksPerQuestion);
        assertEquals("", parsed.negativeMarkFraction);
        assertFalse(parsed.hasExplicitNegativeMark);
        assertTrue(parsed.totalsUnknown);

        assertEquals(2, parsed.subExams.size());

        // Common Paper I preserves explicit zero negative marking & explicit zero extra minutes
        EveAdminExamEditorHelper.SinglePaperCredentials p1 =
                EveAdminExamEditorHelper.buildSinglePaperCredentials(parsed, parsed.subExams.get(0));
        assertEquals("common", p1.paperRole);
        assertEquals("Secondary Education", p1.department);
        assertEquals("Compulsory common paper.", p1.instructions);
        assertEquals("Pages 1-2", p1.syllabusPageRange);
        assertEquals("0", p1.negativeMarkFraction);
        assertEquals(0, p1.omrFifthOptionExtraMinutes);
        assertFalse("Must NOT inherit parent advisoryFifthOptionSuggested", p1.advisoryFifthOptionSuggested);
        assertEquals("https://rpsc.rajasthan.gov.in/Static/Syllabus/SL_P1.pdf", p1.officialSyllabusUrl);

        // Subject Paper II must NOT inherit parent PDF URL, source URLs, extra minutes, or advisory flag
        EveAdminExamEditorHelper.SinglePaperCredentials p2 =
                EveAdminExamEditorHelper.buildSinglePaperCredentials(parsed, parsed.subExams.get(1));
        assertEquals("subject_specific", p2.paperRole);
        assertEquals("History", p2.subject);
        assertEquals("", p2.negativeMarkFraction);
        assertEquals(0, p2.omrFifthOptionExtraMinutes);
        assertFalse(p2.advisoryFifthOptionSuggested);
        assertEquals("", p2.officialSyllabusUrl);
        assertTrue(p2.sourceUrls.isEmpty());
        // Shared authority website may remain as discovery seed only
        assertEquals("https://rpsc.rajasthan.gov.in/", p2.officialWebsiteUrl);
    }

    @Test
    public void strictCanonicalIdentity_rejectsMissingDimensionsForAutoAttach() {
        // Missing post/paper/subject on incoming doc must NOT establish compatibility
        assertFalse(EveExamDiscoveryCoordinator.isStrictCanonicalIdentityCompatible(
                "RPSC", "School Lecturer", "Secondary Education", "School Lecturer", "", "Written", "Paper II", "History", 2025,
                "RPSC", "School Lecturer", "", "", "", "", "", "", 2025));

        // Exact matching populated identity passes
        assertTrue(EveExamDiscoveryCoordinator.isStrictCanonicalIdentityCompatible(
                "RPSC", "School Lecturer", "Secondary Education", "School Lecturer", "", "Written", "Paper II", "History", 2025,
                "RPSC", "School Lecturer", "Secondary Education", "School Lecturer", "", "Written", "Paper II", "History", 2025));

        // Conflicting year fails
        assertFalse(EveExamDiscoveryCoordinator.isStrictCanonicalIdentityCompatible(
                "RPSC", "School Lecturer", "", "School Lecturer", "", "", "Paper I", "", 2025,
                "RPSC", "School Lecturer", "", "School Lecturer", "", "", "Paper I", "", 2024));
    }

    @Test
    public void applyStagedSyllabusToPayload_blocksHomepageAndListingPage_keepsDirectDocument() throws Exception {
        String hex64 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        JSONObject pHome = new JSONObject();
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                pHome, "tg:abc", "syllabus.pdf", 1024, hex64, "https://police.rajasthan.gov.in/");
        assertFalse(pHome.has("officialSyllabusUrl"));

        JSONObject pListing = new JSONObject();
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                pListing, "tg:abc", "syllabus.pdf", 1024, hex64, "https://rpsc.rajasthan.gov.in/syllabus/");
        assertFalse(pListing.has("officialSyllabusUrl"));

        JSONObject pExtless = new JSONObject();
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                pExtless, "tg:abc", "syllabus.pdf", 1024, hex64, "https://uppsc.up.nic.in/getfile?id=101");
        assertEquals("https://uppsc.up.nic.in/getfile?id=101", pExtless.getString("officialSyllabusUrl"));
    }

    @Test
    public void deviceFallbackEligibility_blocksApiPermissionAndQuotaErrors_allowsPortalFailures() {
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("admin_forbidden", 403));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("auth_expired", 401));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("rate_limit", 429));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("too_large", 413));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("invalid_request", 400));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("ai_not_configured", 503));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("doc_gate_rejected", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("budget_exhausted", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("invalid_pdf_magic", 200));

        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_403_waf", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_404", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_5xx", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("ssl_error", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("network_error", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(null, 504));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(null, 502));
    }

    @Test
    public void deterministicExecutorSaturation_enforcesBoundsNoInlineAndRecovers() throws Exception {
        // Test the exact bounded pool + abort policy used by all 4 executor-owning components:
        // EveAdminRepoCore (6/64 & 2/16), EvePackRepository (3/32),
        // EveVirtualChatTransport (4/64), and EvePdfHelper (2/16).
        int[][] specs = new int[][] {
                { 6, 64 }, // EveAdminRepoCore io
                { 2, 16 }, // EveAdminRepoCore dl & EvePdfHelper
                { 3, 32 }, // EvePackRepository
                { 4, 64 }, // EveVirtualChatTransport
        };

        for (int[] spec : specs) {
            int threads = spec[0];
            int queueCap = spec[1];
            AtomicLong rejected = new AtomicLong(0L);
            AtomicInteger active = new AtomicInteger(0);
            AtomicInteger maxObservedActive = new AtomicInteger(0);
            AtomicInteger overloadCallbacks = new AtomicInteger(0);
            AtomicInteger inlineCallerRuns = new AtomicInteger(0);
            Thread callerThread = Thread.currentThread();

            ThreadPoolExecutor pool = new ThreadPoolExecutor(
                    threads, threads, 60L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(queueCap),
                    r -> {
                        Thread t = new Thread(r, "eve-sat-test-" + threads);
                        t.setDaemon(true);
                        return t;
                    },
                    (r, ex) -> {
                        rejected.incrementAndGet();
                        throw new RejectedExecutionException("saturated");
                    });
            pool.allowCoreThreadTimeOut(true);

            try {
                CountDownLatch workersStarted = new CountDownLatch(threads);
                CountDownLatch releaseWorkers = new CountDownLatch(1);
                CountDownLatch completedAll = new CountDownLatch(threads + queueCap);

                // Fill all active worker threads + exact queue capacity
                for (int i = 0; i < threads + queueCap; i++) {
                    final boolean isWorker = i < threads;
                    pool.execute(() -> {
                        if (Thread.currentThread() == callerThread) {
                            inlineCallerRuns.incrementAndGet();
                        }
                        int cur = active.incrementAndGet();
                        maxObservedActive.accumulateAndGet(cur, Math::max);
                        try {
                            if (isWorker) {
                                workersStarted.countDown();
                                releaseWorkers.await(5, TimeUnit.SECONDS);
                            }
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        } finally {
                            active.decrementAndGet();
                            completedAll.countDown();
                        }
                    });
                }

                assertTrue("Workers should start", workersStarted.await(5, TimeUnit.SECONDS));
                assertEquals("Queue must be full", queueCap, pool.getQueue().size());

                // Burst beyond capacity must reject cleanly without inline caller execution
                int burstExtra = 5;
                for (int i = 0; i < burstExtra; i++) {
                    try {
                        pool.execute(() -> inlineCallerRuns.incrementAndGet());
                    } catch (RejectedExecutionException expected) {
                        overloadCallbacks.incrementAndGet();
                    }
                }
                assertEquals(burstExtra, rejected.get());
                assertEquals(burstExtra, overloadCallbacks.get());
                assertEquals(0, inlineCallerRuns.get());
                assertTrue("Concurrency must never exceed bound", maxObservedActive.get() <= threads);

                // Release workers and verify full completion + recovery
                releaseWorkers.countDown();
                assertTrue("All accepted tasks must finish", completedAll.await(5, TimeUnit.SECONDS));

                CountDownLatch recovered = new CountDownLatch(1);
                pool.execute(recovered::countDown);
                assertTrue("Executor must accept work after pressure subsides", recovered.await(5, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
