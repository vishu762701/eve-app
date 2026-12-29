package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.telegram.ui.eve.exams.EvePdfHelper;
import org.telegram.ui.eve.rooms.EveVirtualChatTransport;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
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
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_404", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_5xx", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("ssl_error", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("network_error", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(null, 504));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(null, 502));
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

    @Test
    public void fullTopLevelAndUntimedContract_preservesAllBackendFieldsAndDistinctions() throws Exception {
        String backendJson = "{"
                + "\"officialName\":\"UPPSC PCS Combined State Exam\","
                + "\"conductingBoard\":\"UPPSC\","
                + "\"category\":\"State PSC\","
                + "\"post\":\"Deputy Collector\","
                + "\"department\":\"Home\","
                + "\"level\":\"Graduate\","
                + "\"stage\":\"Prelims\","
                + "\"paper\":\"Paper I\","
                + "\"paperRole\":\"common\","
                + "\"subject\":\"General Studies\","
                + "\"sectionLabel\":\"GS-I\","
                + "\"instructions\":\"Read carefully before attempting.\","
                + "\"syllabusPageRange\":\"Pages 3-6\","
                + "\"isBundle\":true,"
                + "\"availablePapers\":[\"Paper I\",\"Paper II\"],"
                + "\"availableSubjects\":[\"History\",\"Geography\"],"
                + "\"documentCandidates\":[{\"url\":\"https://uppsc.up.nic.in/files/pcs_2025.pdf\",\"label\":\"Official PDF\",\"kind\":\"pdf\",\"pageRange\":\"Pages 3-6\",\"source\":\"model_allowlisted\"}],"
                + "\"questionCount\":150,"
                + "\"totalMarks\":200,"
                + "\"timeLimitMinutes\":0,"
                + "\"baseTimeLimitMinutes\":0,"
                + "\"isUntimed\":true,"
                + "\"omrFifthOptionExtraMinutes\":0,"
                + "\"negativeMarkFraction\":null,"
                + "\"negativeMarkUnknown\":true,"
                + "\"officialYear\":2025,"
                + "\"subExams\":["
                + "  {\"examName\":\"Paper II History\",\"paper\":\"Paper II\",\"paperRole\":\"subject_specific\",\"subject\":\"History\",\"questionCount\":150,\"totalMarks\":300,\"timeLimitMinutes\":0,\"isUntimed\":true,\"omrFifthOptionExtraMinutes\":0,\"negativeMarkFraction\":null,\"negativeMarkUnknown\":true,\"syllabusPageRange\":\"Pages 5-14\",\"documentCandidates\":[{\"url\":\"https://uppsc.up.nic.in/files/history.pdf\",\"label\":\"History\",\"kind\":\"pdf\",\"pageRange\":\"Pages 5-14\",\"source\":\"model_allowlisted\"}]},"
                + "  {\"examName\":\"Paper II Geography\",\"paper\":\"Paper II\",\"paperRole\":\"subject_specific\",\"subject\":\"Geography\",\"questionCount\":150,\"totalMarks\":300,\"timeLimitMinutes\":180,\"omrFifthOptionExtraMinutes\":null,\"omrExtraMinutesUnknown\":true,\"negativeMarkFraction\":\"0\",\"syllabusPageRange\":\"Pages 15-22\"}"
                + "]"
                + "}";

        EveAdminModels.AiExamLookupResult parsed = EveAdminModels.AiExamLookupResult.fromJson(new JSONObject(backendJson));
        assertEquals("Deputy Collector", parsed.post);
        assertEquals("Home", parsed.department);
        assertEquals("Graduate", parsed.level);
        assertEquals("Prelims", parsed.stage);
        assertEquals("Paper I", parsed.paper);
        assertEquals("common", parsed.paperRole);
        assertEquals("General Studies", parsed.subject);
        assertEquals("GS-I", parsed.sectionLabel);
        assertEquals("Read carefully before attempting.", parsed.instructions);
        assertEquals("Pages 3-6", parsed.syllabusPageRange);
        assertTrue(parsed.isUntimed);
        assertFalse(parsed.timeUnknown);
        assertFalse(parsed.totalsUnknown);
        assertTrue(parsed.hasExplicitOmrExtraMinutes);
        assertEquals(0, parsed.omrFifthOptionExtraMinutes);
        assertTrue(parsed.negativeMarkUnknown);
        assertEquals(2, parsed.availablePapers.size());
        assertEquals(2, parsed.availableSubjects.size());
        assertEquals(1, parsed.documentCandidates.size());
        assertEquals("https://uppsc.up.nic.in/files/pcs_2025.pdf", parsed.documentCandidates.get(0).url);

        EveAdminModels.AiExamSubPaper hist = parsed.subExams.get(0);
        EveAdminModels.AiExamSubPaper geo = parsed.subExams.get(1);
        EveAdminExamEditorHelper.SinglePaperCredentials histCreds =
                EveAdminExamEditorHelper.buildSinglePaperCredentials(parsed, hist);
        EveAdminExamEditorHelper.SinglePaperCredentials geoCreds =
                EveAdminExamEditorHelper.buildSinglePaperCredentials(parsed, geo);

        assertTrue(histCreds.isUntimed);
        assertFalse(histCreds.timeUnknown);
        assertFalse(histCreds.totalsUnknown);
        assertTrue(histCreds.hasExplicitOmrExtraMinutes);
        assertEquals(0, histCreds.omrFifthOptionExtraMinutes);
        assertTrue(histCreds.negativeMarkUnknown);
        assertEquals("Pages 5-14", histCreds.syllabusPageRange);
        assertEquals(1, histCreds.documentCandidates.size());

        assertFalse(geoCreds.isUntimed);
        assertFalse(geoCreds.timeUnknown);
        assertFalse(geoCreds.hasExplicitOmrExtraMinutes);
        assertFalse(geoCreds.negativeMarkUnknown);
        assertEquals("0", geoCreds.negativeMarkFraction);
        assertEquals("Pages 15-22", geoCreds.syllabusPageRange);
        assertEquals(0, geoCreds.documentCandidates.size());
    }

    @Test
    public void callbackSnapshot_detectsAccountABASlotReuseAndDestroy() {
        EveAdminExamEditorHelper.CallbackSnapshot snap =
                new EveAdminExamEditorHelper.CallbackSnapshot("uid-A", 0, 1L, 3, 7);
        assertTrue(snap.matches(false, true, "uid-A", 0, 1L, 3, 7));
        // Same account slot (0) and same UID after A->B->A MUST be stale when generation incremented
        assertFalse(snap.matches(false, true, "uid-A", 0, 3L, 3, 7));
        // Changed owner UID on same slot MUST be stale
        assertFalse(snap.matches(false, true, "uid-B", 0, 1L, 3, 7));
        // Destroyed or admin unavailable MUST be stale
        assertFalse(snap.matches(true, true, "uid-A", 0, 1L, 3, 7));
        assertFalse(snap.matches(false, false, "uid-A", 0, 1L, 3, 7));
        // Selection generation or operation sequence change MUST be stale
        assertFalse(snap.matches(false, true, "uid-A", 0, 1L, 4, 7));
        assertFalse(snap.matches(false, true, "uid-A", 0, 1L, 3, 8));
    }

    @Test
    public void evePdfHelper_rejectsNonPositiveBudgetAndEnforcesStreamingDeadline() throws Exception {
        // Non-positive budgets must abort immediately instead of resetting to 20s default
        assertEquals(null, EvePdfHelper.fetchOfficialPdfFromDevice(
                Collections.singletonList("https://police.rajasthan.gov.in/uploads/test.pdf"), null, 0L));
        assertEquals(null, EvePdfHelper.fetchOfficialPdfFromDevice(
                Collections.singletonList("https://police.rajasthan.gov.in/uploads/test.pdf"), null, -500L));

        // Already-expired monotonic deadline must return null without reading bytes
        byte[] sample = "%PDF-1.4\nhello world".getBytes("UTF-8");
        InputStream expiredIs = new ByteArrayInputStream(sample);
        assertEquals(null, EvePdfHelper.readStreamBoundedWithDeadline(
                expiredIs, System.nanoTime() - 1_000_000L, 1024));

        // Valid monotonic deadline reads complete payload cleanly
        InputStream validIs = new ByteArrayInputStream(sample);
        byte[] out = EvePdfHelper.readStreamBoundedWithDeadline(
                validIs, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), 1024);
        assertNotNull(out);
        assertEquals(sample.length, out.length);

        // Exceeding maxBytes returns null
        InputStream tooBigIs = new ByteArrayInputStream(sample);
        assertEquals(null, EvePdfHelper.readStreamBoundedWithDeadline(
                tooBigIs, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), 4));
    }

    @Test
    public void productionSubmissionHelpers_preventReservationLeakCallbackOnceAndRecover() throws Exception {
        final AtomicInteger maxActive = new AtomicInteger(0);
        final AtomicInteger active = new AtomicInteger(0);
        final AtomicInteger maxQueue = new AtomicInteger(0);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1),
                r -> {
                    Thread t = new Thread(r, "eve-prod-seam-test");
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    throw new RejectedExecutionException("saturated");
                });
        try {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            Set<String> inFlight = new HashSet<>();

            // Task 1 occupies the single worker thread
            assertTrue(EveVirtualChatTransport.submitMediaDownloadWithReservation(pool, inFlight, "url-1", () -> {
                int c = active.incrementAndGet();
                maxActive.accumulateAndGet(c, Math::max);
                try {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    synchronized (inFlight) {
                        inFlight.remove("url-1");
                    }
                    active.decrementAndGet();
                    done.countDown();
                }
            }, null));
            assertTrue(started.await(5, TimeUnit.SECONDS));

            // Task 2 fills the single queue slot
            assertTrue(EvePdfHelper.submitBoundedPdfTask(pool, () -> {
                int c = active.incrementAndGet();
                maxActive.accumulateAndGet(c, Math::max);
                active.decrementAndGet();
                done.countDown();
            }, null));
            maxQueue.accumulateAndGet(pool.getQueue().size(), Math::max);
            assertEquals(1, maxQueue.get());

            // Task 3 MUST be rejected cleanly, fire overload callback EXACTLY once,
            // AND release "url-rejected" from inFlight immediately!
            final AtomicInteger mediaOverloads = new AtomicInteger(0);
            assertFalse(EveVirtualChatTransport.submitMediaDownloadWithReservation(
                    pool, inFlight, "url-rejected", () -> {}, mediaOverloads::incrementAndGet));
            assertEquals(1, mediaOverloads.get());
            assertFalse("Rejected media download must NOT leak reservation in inFlight",
                    inFlight.contains("url-rejected"));

            // EvePdfHelper & EveAdminRepoCore production submission seams fire overload exactly once
            final AtomicInteger pdfOverloads = new AtomicInteger(0);
            assertFalse(EvePdfHelper.submitBoundedPdfTask(pool, () -> {}, pdfOverloads::incrementAndGet));
            assertEquals(1, pdfOverloads.get());

            final AtomicInteger adminOverloads = new AtomicInteger(0);
            assertFalse(EveAdminRepoCore.submitBoundedTask(pool, () -> {}, adminOverloads::incrementAndGet, null));
            assertEquals(1, adminOverloads.get());

            // Release saturation and confirm retry succeeds with the previously rejected media key!
            release.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertTrue("Concurrency bound must never be exceeded", maxActive.get() <= 1);

            CountDownLatch retried = new CountDownLatch(1);
            assertTrue(EveVirtualChatTransport.submitMediaDownloadWithReservation(
                    pool, inFlight, "url-rejected", () -> {
                        synchronized (inFlight) {
                            inFlight.remove("url-rejected");
                        }
                        retried.countDown();
                    }, null));
            assertTrue("Previously rejected media key must succeed on retry after capacity returns",
                    retried.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void r1_stagedSyllabusResultParsesExtractedCredentialsPostAndLevel() throws Exception {
        String json = "{"
                + "\"staged\":true,"
                + "\"syllabusUrl\":\"/api/admin/ai/syllabus-stage/preview?k=syllabi%2Ftest.pdf\","
                + "\"syllabusFileName\":\"test.pdf\","
                + "\"verificationStatus\":\"verified_official\","
                + "\"captureMethod\":\"worker_fetch\","
                + "\"post\":\"Constable\","
                + "\"level\":\"12th\","
                + "\"stage\":\"Written Exam\","
                + "\"paper\":\"Paper I\","
                + "\"paperRole\":\"standalone\","
                + "\"extractedCredentials\":{"
                + "  \"questionCount\":150,"
                + "  \"writtenMarks\":150,"
                + "  \"timeLimitMinutes\":120,"
                + "  \"negativeMarkFraction\":\"1/4\","
                + "  \"sections\":[{\"name\":\"A: Reasoning\",\"questionCount\":60,\"marks\":60,\"pageNumber\":7}],"
                + "  \"excludedStageTotals\":[{\"label\":\"PET 30 marks\",\"marks\":30,\"pageNumber\":7}],"
                + "  \"sourcePages\":[7],"
                + "  \"factSource\":\"pdf_extracted\","
                + "  \"confidence\":\"high\","
                + "  \"reviewRequired\":false,"
                + "  \"warnings\":[]"
                + "}"
                + "}";
        EveAdminModels.StagedSyllabusResult res = EveAdminModels.StagedSyllabusResult.fromJson(new JSONObject(json));
        assertTrue(res.staged);
        assertEquals("Constable", res.post);
        assertEquals("12th", res.level);
        assertNotNull(res.extractedCredentials);
        assertEquals(150, res.extractedCredentials.questionCount);
        assertEquals(150.0, res.extractedCredentials.writtenMarks, 0.001);
        assertEquals(120, res.extractedCredentials.timeLimitMinutes);
        assertEquals("1/4", res.extractedCredentials.negativeMarkFraction);
        assertEquals(1, res.extractedCredentials.sections.size());
        assertEquals(1, res.extractedCredentials.excludedStageTotals.size());
        assertEquals(Collections.singletonList(7), res.extractedCredentials.sourcePages);
        assertTrue(res.extractedCredentials.isHighConfidence());
    }

    @Test
    public void r1_pdfCredentialsOverrideAutoButPreserveManualAndFlagConflicts() {
        EveAdminModels.ExtractedWrittenCredentials creds = new EveAdminModels.ExtractedWrittenCredentials(
                75, 150.0, 90, "1/4",
                Collections.emptyList(), Collections.emptyList(), Collections.singletonList(1),
                "pdf_extracted", "high", false, Collections.emptyList());

        java.util.Map<String, String> owners = new java.util.HashMap<>();
        owners.put("count", "auto");
        owners.put("totalMarks", "auto");
        owners.put("minutes", "manual");
        owners.put("neg", "auto");

        EveAdminExamEditorHelper.PdfCredentialMergeResult merge =
                EveAdminExamEditorHelper.resolveExtractedPdfCredentials(
                        creds, true, owners, "100", "100", "120", "1/3", 0);

        assertEquals(Integer.valueOf(75), merge.applyQuestionCount);
        assertEquals(150.0, merge.applyTotalMarks, 0.001);
        assertEquals("Manual minutes edit must NEVER be overwritten", null, merge.applyTimeLimitMinutes);
        assertEquals("1/4", merge.applyNegativeMark);
        assertTrue(merge.reviewRequired);
        assertFalse(merge.conflicts.isEmpty());
    }

    @Test
    public void r10_validatePack5AFormReportsUntimedZeroExplicitly() {
        EveAdminExamEditorHelper.Pack5AValidation v = EveAdminExamEditorHelper.validatePack5AForm(
                "Sample Exam", "0", "100", "100", "1/4",
                false, "0", "10", "0",
                Collections.emptyList(), "free", "0", "",
                "off", "30", Collections.emptyMap(),
                "", Collections.emptyMap(), 0);
        assertFalse(v.isValid());
        assertTrue("Zero duration must surface explicit untimed-unsupported message",
                v.minutesError.toLowerCase(java.util.Locale.US).contains("untimed"));
    }

    @Test(timeout = 5_000L)
    public void r14_readStreamBoundedWithDeadlineUnblocksHangingStreamAndCancellation() throws Exception {
        java.io.PipedOutputStream pos = new java.io.PipedOutputStream();
        java.io.PipedInputStream pis = new java.io.PipedInputStream(pos);
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(120L);
            long startMs = System.currentTimeMillis();
            byte[] out = EvePdfHelper.readStreamBoundedWithDeadline(pis, deadline, 1024);
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertEquals(null, out);
            assertTrue("Hanging read must return promptly near deadline (got " + elapsedMs + "ms)",
                    elapsedMs >= 90L && elapsedMs < 1_500L);
            assertFalse("Watcher must not leak thread interrupt status", Thread.currentThread().isInterrupted());
        } finally {
            try { pos.close(); } catch (Throwable ignored) {}
            try { pis.close(); } catch (Throwable ignored) {}
        }

        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(true);
        assertEquals(null, EvePdfHelper.readStreamBoundedWithDeadline(
                new ByteArrayInputStream("abc".getBytes()),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5), 1024, null, cancelled));
    }

    @Test(timeout = 5_000L)
    public void r6_delayedEofUninterruptibleStreamRejectsPartialBytesAndPreservesUnrelatedInterrupt() throws Exception {
        // Exact independent probe: 1 byte returned immediately, ignores interrupt until EOF at 255ms under 120ms deadline.
        InputStream delayedEof = new InputStream() {
            private int calls = 0;

            @Override
            public int read() {
                if (calls++ == 0) {
                    return 'X';
                }
                long target = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(255L);
                while (System.nanoTime() < target) {
                    try {
                        Thread.sleep(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(target - System.nanoTime())));
                    } catch (InterruptedException ignored) {
                        // Intentionally ignore interruption until late EOF!
                    }
                }
                return -1;
            }
        };
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(120L);
        byte[] result = EvePdfHelper.readStreamBoundedWithDeadline(delayedEof, deadline, 1024);
        assertEquals("Late EOF partial byte must NEVER be returned past deadline", null, result);

        // Worker reuse: healthy stream on the same thread immediately succeeds afterward.
        byte[] ok = EvePdfHelper.readStreamBoundedWithDeadline(
                new ByteArrayInputStream("%PDF-1.4".getBytes()),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(2), 1024);
        assertNotNull(ok);
        assertEquals("%PDF-1.4", new String(ok));

        // Pre-existing unrelated interrupt status MUST be preserved (both normal read and InterruptedIOException)!
        try {
            Thread.currentThread().interrupt();
            byte[] preIntNormal = EvePdfHelper.readStreamBoundedWithDeadline(
                    new ByteArrayInputStream("ok".getBytes()),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(2), 1024);
            assertEquals("ok", new String(preIntNormal));
            assertTrue("Pre-existing unrelated thread interrupt must be preserved on normal read",
                    Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        java.io.PipedOutputStream pos = new java.io.PipedOutputStream();
        java.io.PipedInputStream pis = new java.io.PipedInputStream(pos);
        try {
            Thread.currentThread().interrupt();
            try {
                EvePdfHelper.readStreamBoundedWithDeadline(
                        pis, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100L), 1024);
            } catch (java.io.InterruptedIOException expected) {
                // Expected when caller entered already interrupted and PipedInputStream checks wait().
            }
            assertTrue("Pre-existing unrelated thread interrupt must be preserved after InterruptedIOException",
                    Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted(); // Clean up test thread state
            try { pos.close(); } catch (Throwable ignored) {}
            try { pis.close(); } catch (Throwable ignored) {}
        }
    }

    @Test(timeout = 5_000L)
    public void r6_slowCloseDoesNotBlockSharedDeadlineWatcher() throws Exception {
        InputStream slowClose = new InputStream() {
            @Override public int read() {
                try { Thread.sleep(200L); } catch (InterruptedException ignored) {}
                return -1;
            }
            @Override public void close() {
                try { Thread.sleep(800L); } catch (InterruptedException ignored) {}
            }
        };
        Thread t1 = new Thread(() -> {
            try {
                EvePdfHelper.readStreamBoundedWithDeadline(
                        slowClose, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60L), 1024);
            } catch (Throwable ignored) {}
        });
        t1.start();
        Thread.sleep(90L); // Ensure t1's watcher has dispatched slow close()

        java.io.PipedOutputStream pos2 = new java.io.PipedOutputStream();
        java.io.PipedInputStream pis2 = new java.io.PipedInputStream(pos2);
        try {
            long start = System.currentTimeMillis();
            byte[] out2 = EvePdfHelper.readStreamBoundedWithDeadline(
                    pis2, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100L), 1024);
            long elapsed = System.currentTimeMillis() - start;
            assertEquals(null, out2);
            assertTrue("Shared watcher must not be stalled by another stream's slow close() (got " + elapsed + "ms)",
                    elapsed < 450L);
        } finally {
            try { pos2.close(); } catch (Throwable ignored) {}
            try { pis2.close(); } catch (Throwable ignored) {}
            t1.join(2_000L);
        }
    }

    @Test
    public void r4_r5_ownershipProtectionDisputedEmptyFieldsAndDistinctFileKeys() {
        java.util.Map<String, String> owners = new java.util.HashMap<>();
        owners.put("minutes", "manual");
        owners.put("count", "pdf_verified");
        owners.put("totalMarks", "auto");
        owners.put("sections", "manual");

        assertTrue(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "minutes"));
        assertTrue(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "count"));
        assertTrue(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "sections"));
        assertFalse(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "totalMarks"));
        assertFalse(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "neg"));

        // Disputed (reviewRequired=true) PDF MUST NOT auto-apply even to empty fields!
        EveAdminModels.ExtractedWrittenCredentials disputed = new EveAdminModels.ExtractedWrittenCredentials(
                120, 150.0, 90, "1/4",
                Collections.singletonList(new EveAdminModels.ExtractedCredentialSection("A", 120, 150.0, 1)),
                Collections.emptyList(), Collections.singletonList(1),
                "pdf_extracted", "review_required", true,
                Collections.singletonList("Conflicting questionCount"));
        EveAdminExamEditorHelper.PdfCredentialMergeResult disputedMerge =
                EveAdminExamEditorHelper.resolveExtractedPdfCredentials(
                        disputed, true, Collections.emptyMap(), "", "", "", "", 0);
        assertEquals(null, disputedMerge.applyQuestionCount);
        assertEquals(null, disputedMerge.applyTotalMarks);
        assertEquals(null, disputedMerge.applyTimeLimitMinutes);
        assertEquals(null, disputedMerge.applyNegativeMark);
        assertFalse(disputedMerge.applySections);
        assertTrue(disputedMerge.reviewRequired);

        // Intentional manual clear ("") MUST be preserved and flagged as conflict!
        EveAdminModels.ExtractedWrittenCredentials verified = new EveAdminModels.ExtractedWrittenCredentials(
                150, 150.0, 120, "1/4",
                Collections.singletonList(new EveAdminModels.ExtractedCredentialSection("A", 150, 150.0, 7)),
                Collections.emptyList(), Collections.singletonList(7),
                "pdf_extracted", "high", false, Collections.emptyList());
        EveAdminExamEditorHelper.PdfCredentialMergeResult clearMerge =
                EveAdminExamEditorHelper.resolveExtractedPdfCredentials(
                        verified, true, owners, "100", "100", "", "1/4", 1);
        assertEquals("Intentional manual clear on minutes must stay null", null, clearMerge.applyTimeLimitMinutes);
        assertFalse("Manual sections must NEVER be replaced", clearMerge.applySections);
        assertTrue(clearMerge.reviewRequired);

        // Consecutive different files with identical exam & empty URL MUST produce distinct request keys!
        String kA = EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey("exam|u=", "%PDF-1.4 file A".getBytes());
        String kB = EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey("exam|u=", "%PDF-1.4 file B".getBytes());
        String kA2 = EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey("exam|u=", "%PDF-1.4 file A".getBytes());
        assertFalse("Different selected files must not collide on empty URL", kA.equals(kB));
        assertEquals("Identical bytes should produce identical key", kA, kA2);
    }

    @Test
    public void r19_draftAttachmentCompatibilityRejectsOwnerChange() {
        assertFalse(EveAdminExamEditorHelper.isDraftAttachmentCompatible(
                "user-B", "user-A", "k1", "k1", false));
        assertTrue(EveAdminExamEditorHelper.isDraftAttachmentCompatible(
                "user-A", "user-A", "k1", "k1", false));
        assertFalse(EveAdminExamEditorHelper.isDraftAttachmentCompatible(
                "user-A", "user-A", "k1", "k1", true));
    }

    @Test
    public void p3_2_r0a_clearPdfFieldOwnersPreservesManualAndAuto() {
        java.util.Map<String, String> owners = new java.util.HashMap<>();
        owners.put("count", "pdf_verified");
        owners.put("sections", "pdf_extracted");
        owners.put("minutes", "manual");
        owners.put("category", "auto");
        EveAdminExamEditorHelper.clearPdfFieldOwners(owners);
        assertFalse("pdf_verified owner must be cleared on discard/scope change", owners.containsKey("count"));
        assertFalse("pdf_extracted owner must be cleared on discard/scope change", owners.containsKey("sections"));
        assertEquals("manual", owners.get("minutes"));
        assertEquals("auto", owners.get("category"));
        assertTrue(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "minutes"));
        assertFalse(EveAdminExamEditorHelper.isProtectedFromAiOverride(owners, "sections"));
    }

    @Test
    public void p3_2_r0b_precomputedShaRequestKeySeparatesEqualSizePdfs() {
        byte[] a = "%PDF-1.4 payload-AAA".getBytes();
        byte[] b = "%PDF-1.4 payload-BBB".getBytes();
        assertEquals(a.length, b.length);
        String shaA = EvePdfHelper.sha256Hex(a);
        String shaB = EvePdfHelper.sha256Hex(b);
        assertEquals(64, shaA.length());
        assertFalse(shaA.equals(shaB));
        String keyA = EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey("exam|u=", shaA);
        String keyB = EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey("exam|u=", shaB);
        String keyA2 = EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey("exam|u=", a);
        assertFalse(keyA.equals(keyB));
        assertEquals(keyA, keyA2);
    }

    @Test(timeout = 5_000L)
    public void p3_2_r0d_streamReadHandleCancelsBlockedReadPromptlyBeforeDeadline() throws Exception {
        final java.io.PipedOutputStream out = new java.io.PipedOutputStream();
        final java.io.PipedInputStream in = new java.io.PipedInputStream(out);
        final EvePdfHelper.StreamReadHandle handle = new EvePdfHelper.StreamReadHandle();
        final CountDownLatch readStarted = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<byte[]> resultRef =
                new java.util.concurrent.atomic.AtomicReference<>(new byte[] { 1 });
        final java.util.concurrent.atomic.AtomicReference<Throwable> errRef =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        final java.util.concurrent.atomic.AtomicLong elapsedMs = new java.util.concurrent.atomic.AtomicLong(0L);

        Thread reader = new Thread(() -> {
            long start = System.nanoTime();
            try {
                readStarted.countDown();
                byte[] res = EvePdfHelper.readStreamBoundedWithDeadline(
                        in,
                        start + TimeUnit.MILLISECONDS.toNanos(2_500L),
                        1024,
                        null,
                        null,
                        handle);
                resultRef.set(res);
            } catch (Throwable t) {
                errRef.set(t);
            } finally {
                elapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            }
        }, "p3-2-r0d-reader");
        reader.start();

        assertTrue("Reader thread should enter read promptly", readStarted.await(1, TimeUnit.SECONDS));
        Thread.sleep(60L);
        long cancelAt = System.nanoTime();
        handle.cancel();
        reader.join(2_000L);
        long cancelLatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt);

        assertFalse("Reader thread must exit promptly after cancel()", reader.isAlive());
        assertNull("Unexpected exception on cancel()", errRef.get());
        assertNull("Cancelled read must return null", resultRef.get());
        assertTrue("Cancellation must return well before the 2500ms deadline (actual elapsed=" + elapsedMs.get()
                + "ms, cancelLatency=" + cancelLatencyMs + "ms)", elapsedMs.get() < 1_500L);
        try {
            out.close();
        } catch (Throwable ignored) {
        }
    }

    @Test
    public void p3_3_r15_preCancelledStreamReadHandleAbortsDeviceFetchImmediately() {
        EvePdfHelper.StreamReadHandle handle = new EvePdfHelper.StreamReadHandle();
        handle.cancel();
        long t0 = System.nanoTime();
        EvePdfHelper.ClientFetchedPdf res = EvePdfHelper.fetchOfficialPdfFromDevice(
                Collections.singletonList("https://rpsc.rajasthan.gov.in/Static/Syllabus/sample.pdf"),
                "RPSC",
                20_000L,
                handle);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertNull("Pre-cancelled handle must never return a fetched PDF", res);
        assertTrue("Pre-cancelled handle must abort immediately (elapsed=" + elapsedMs + "ms)", elapsedMs < 200L);
    }

    @Test
    public void p3_4a_r3_filterEligibleFallbackUrlsExcludesPressNotesResultsAndHttp() {
        java.util.List<String> raw = java.util.Arrays.asList(
                "https://rpsc.rajasthan.gov.in/Static/PressNotes/notice_2026.pdf",
                "https://rpsc.rajasthan.gov.in/Static/PressNotes_2026.pdf",
                "https://rpsc.rajasthan.gov.in/Static/Result/12345.pdf",
                "https://ssc.gov.in/answer-key/cgl_2026.pdf",
                "https://tnpsc.gov.in/press%20release/exam_notice.pdf",
                "http://tnpsc.gov.in/syllabus/g2.pdf",
                "https://tnpsc.gov.in/syllabus/g2.pdf",
                "https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf",
                "https://tnpsc.gov.in/syllabus/g2.pdf"
        );
        java.util.List<String> filtered = EveExamDiscoveryCoordinator.filterEligibleFallbackUrls(raw);
        assertEquals(2, filtered.size());
        assertEquals("https://tnpsc.gov.in/syllabus/g2.pdf", filtered.get(0));
        assertEquals("https://rpsc.rajasthan.gov.in/Static/Syllabus/ras_2026.pdf", filtered.get(1));
    }

    @Test
    public void p3_4a_r1_catalogBadgeAndOfflineFallbackPolicyStayHonest() {
        assertEquals("Verified Vault", EveExamDiscoveryCoordinator.honestCatalogSourceBadge("vault_verified"));
        assertEquals("Catalog", EveExamDiscoveryCoordinator.honestCatalogSourceBadge("admin_curated"));
        assertEquals("Official Portal", EveExamDiscoveryCoordinator.honestCatalogSourceBadge("adapter_listing"));
        assertEquals("Board Seed", EveExamDiscoveryCoordinator.honestCatalogSourceBadge("directory_seed"));
        assertTrue(EveExamDiscoveryCoordinator.shouldKeepOfflineCatalogFallback(0));
        assertTrue(EveExamDiscoveryCoordinator.shouldKeepOfflineCatalogFallback(503));
        assertTrue(EveExamDiscoveryCoordinator.shouldKeepOfflineCatalogFallback(429));
        assertFalse(EveExamDiscoveryCoordinator.shouldKeepOfflineCatalogFallback(401));
        assertFalse(EveExamDiscoveryCoordinator.shouldKeepOfflineCatalogFallback(403));
    }

    @Test
    public void p3_4a_r3_officialUrlBadgeNeverInfersSyncedFromOutlineHashAlone() {
        String validSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        EveAdminModels.MarkingRules verifiedRules = new EveAdminModels.MarkingRules(
                100.0, 100, 1, 1, 1, 4, "0.25", false, 0, 1, "0", 0, 1, "0", 10.0, 0,
                "Test Exam", "TEST", true, true);
        EveAdminModels.MarkingRules unverifiedRules = new EveAdminModels.MarkingRules(
                100.0, 100, 1, 1, 1, 4, "0.25", false, 0, 1, "0", 0, 1, "0", 10.0, 0,
                "Test Exam", "TEST", true, false);
        EveAdminModels.AdminExamItem outlineOnly = new EveAdminModels.AdminExamItem(
                "ex1", "Test", "Cat", 60, 100, "T1", "0.25", "draft", "", "",
                "", "", "", "", "", -1, "", "english", "mixed",
                java.util.Collections.emptyMap(), false, "00:00", "", "idle", "", 0L, 0L, 0L,
                0, 1, null, 0, 0, "outline text", 0, false, 20, 3, 1, 0, 0, "", "", 0L,
                "https://tnpsc.gov.in/syllabus/g2.pdf", validSha, 1000L, 0, 0, 0, "free", 0, "",
                true, true, true, true, "off", 0, java.util.Collections.emptyMap(), 30, 0L,
                verifiedRules, java.util.Collections.emptyList(), "");
        assertEquals("URL Set", EveAdminExamDetailSyllabusTabHelper.resolveOfficialUrlBadge(outlineOnly));

        EveAdminModels.AdminExamItem unverifiedPdf = new EveAdminModels.AdminExamItem(
                "ex2", "Test", "Cat", 60, 100, "T1", "0.25", "draft", "", "",
                "syl.pdf", "/api/exams/ex2/syllabus?k=tg:1", "", "", "", -1, "", "english", "mixed",
                java.util.Collections.emptyMap(), false, "00:00", "", "idle", "", 0L, 100L, 1000L,
                0, 1, null, 0, 0, "", 0, false, 20, 3, 1, 0, 0, "", "", 0L,
                "https://tnpsc.gov.in/syllabus/g2.pdf", validSha, 1000L, 0, 0, 0, "free", 0, "",
                true, true, true, true, "off", 0, java.util.Collections.emptyMap(), 30, 0L,
                unverifiedRules, java.util.Collections.emptyList(), "");
        assertEquals("Unverified", EveAdminExamDetailSyllabusTabHelper.resolveOfficialUrlBadge(unverifiedPdf));

        EveAdminModels.AdminExamItem verifiedPdf = new EveAdminModels.AdminExamItem(
                "ex3", "Test", "Cat", 60, 100, "T1", "0.25", "draft", "", "",
                "syl.pdf", "/api/exams/ex3/syllabus?k=tg:2", "", "", "", -1, "", "english", "mixed",
                java.util.Collections.emptyMap(), false, "00:00", "", "idle", "", 0L, 100L, 1000L,
                0, 1, null, 0, 0, "", 0, false, 20, 3, 1, 0, 0, "", "", 0L,
                "https://tnpsc.gov.in/syllabus/g2.pdf", validSha, 1000L, 0, 0, 0, "free", 0, "",
                true, true, true, true, "off", 0, java.util.Collections.emptyMap(), 30, 0L,
                verifiedRules, java.util.Collections.emptyList(), "");
        assertEquals("Verified", EveAdminExamDetailSyllabusTabHelper.resolveOfficialUrlBadge(verifiedPdf));
    }

    @Test
    public void p3_4a_r1_directorySeedNeverEchoesTypedQueryAsSelectableCard() throws Exception {
        org.json.JSONObject root = new org.json.JSONObject(
                "{\"success\":true,\"data\":{\"matches\":[{"
                        + "\"id\":\"dir_tnpsc\","
                        + "\"displayName\":\"Tamil Nadu Public Service Commission (TNPSC)\","
                        + "\"boardKey\":\"tnpsc\","
                        + "\"boardName\":\"Tamil Nadu Public Service Commission (TNPSC)\","
                        + "\"stateCode\":\"TN\","
                        + "\"portalSeedUrl\":\"https://www.tnpsc.gov.in/English/Syllabus.html\","
                        + "\"sourceCategory\":\"directory_seed\","
                        + "\"requiresScopeSelection\":true"
                        + "}],\"authorities\":[]}}");
        EveAdminModels.CatalogSearchResult res = EveAdminModels.CatalogSearchResult.fromJson("TNPSC Group 2", root);
        // EVE-4B Batch 2.1 (R3): directory_seed must NEVER emit a fake selectable exam card echoing raw typed text.
        EveAdminModels.AiExamSuggestResult suggest = res.toSuggestResult();
        assertEquals(0, suggest.suggestions.size());
        // Raw authority seed metadata remains available on CatalogSearchResult.matches for portal lookup.
        assertEquals(1, res.matches.size());
        EveAdminModels.CatalogSearchMatch rawMatch = res.matches.get(0);
        assertEquals("Tamil Nadu Public Service Commission (TNPSC)", rawMatch.boardName);
        assertEquals("directory_seed", rawMatch.sourceCategory);
        assertTrue(rawMatch.requiresScopeSelection);
        assertEquals("https://www.tnpsc.gov.in/English/Syllabus.html", rawMatch.portalSeedUrl);
    }

    @Test
    public void p3_4a_r4_cacheIdentityKeyIsolatesAccountAndDigestReplacement() {
        String shaA = "1111111111111111111111111111111111111111111111111111111111111111";
        String shaB = "2222222222222222222222222222222222222222222222222222222222222222";
        String url = "/api/exams/ex1/syllabus?k=tg:same";
        String keyA = org.telegram.ui.eve.exams.EvePdfHelper.buildSyllabusCacheIdentityKey("uid1:0", "ex1", url, shaA);
        String keyB = org.telegram.ui.eve.exams.EvePdfHelper.buildSyllabusCacheIdentityKey("uid1:0", "ex1", url, shaB);
        String keyOtherUser = org.telegram.ui.eve.exams.EvePdfHelper.buildSyllabusCacheIdentityKey("uid2:1", "ex1", url, shaA);
        assertNotEquals(keyA, keyB);
        assertNotEquals(keyA, keyOtherUser);
    }

    @Test
    public void p3_4a_r3_formatOfficialSyllabusSubtitleDistinguishesPdfShaFromOutlineHash() {
        String realSha = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        String outlineOnly = EveAdminExamPromptFragment.formatOfficialSyllabusSubtitle(
                "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL", realSha, 0L, false, false);
        assertTrue(outlineOnly.contains("Outline SHA"));
        assertFalse(outlineOnly.contains("PDF SHA"));
        assertFalse(outlineOnly.contains("Verified"));

        String unverifiedPdf = EveAdminExamPromptFragment.formatOfficialSyllabusSubtitle(
                "https://rpsc.rajasthan.gov.in/Static/Syllabus/x.pdf", realSha, 0L, true, false);
        assertTrue(unverifiedPdf.contains("PDF SHA abcdef01"));
        assertTrue(unverifiedPdf.contains("Unverified"));
        assertFalse(unverifiedPdf.contains("Verified"));

        String verifiedPdf = EveAdminExamPromptFragment.formatOfficialSyllabusSubtitle(
                "https://rpsc.rajasthan.gov.in/Static/Syllabus/x.pdf", realSha, 0L, true, true);
        assertTrue(verifiedPdf.contains("PDF SHA abcdef01"));
        assertTrue(verifiedPdf.contains("Verified"));
    }

    @Test
    public void p3_4a_r3_matchesFileSha256RejectsTamperedBytesAndAuthErrorsStayDistinct() throws Exception {
        java.io.File tmp = java.io.File.createTempFile("eve_sha_test", ".pdf");
        tmp.deleteOnExit();
        byte[] content = "%PDF-1.4\n1 0 obj<<>>endobj\n%%EOF\n".getBytes("UTF-8");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
            fos.write(content);
        }
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(content);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        }
        String goodSha = sb.toString();
        String badSha = "0000000000000000000000000000000000000000000000000000000000000000";
        assertTrue(org.telegram.ui.eve.exams.EvePdfHelper.matchesFileSha256(tmp, goodSha));
        assertFalse(org.telegram.ui.eve.exams.EvePdfHelper.matchesFileSha256(tmp, badSha));
        assertFalse(org.telegram.ui.eve.exams.EvePdfHelper.matchesFileSha256(tmp, "short"));
        tmp.delete();

        String err401 = EveExamDiscoveryCoordinator.classifyHonestError(401, "Unauthorized");
        String err403 = EveExamDiscoveryCoordinator.classifyHonestError(403, "Forbidden");
        assertTrue(err401.toLowerCase(java.util.Locale.US).contains("authentication"));
        assertTrue(err403.toLowerCase(java.util.Locale.US).contains("permission denied"));
        assertFalse(err403.toLowerCase(java.util.Locale.US).contains("official authority"));
    }

    @Test
    public void p3_4a_r5_parseExamListPreservesCanonicalSyllabusMetadataAndVerifiedFlag() throws Exception {
        String validSha = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        org.json.JSONArray arr = new org.json.JSONArray(
                "[{\"id\":\"ex_rt\",\"examName\":\"TNPSC Group 2\",\"category\":\"State PSC\","
                        + "\"timeLimitMinutes\":180,\"questionCount\":200,"
                        + "\"syllabusUrl\":\"/api/exams/ex_rt/syllabus?k=tg:100:abc\","
                        + "\"syllabusFileName\":\"495_Group II and IIA prelims.pdf\","
                        + "\"officialSyllabusUrl\":\"https://tnpsc.gov.in/static_pdf/syllabus/495_Group%20II%20and%20IIA%20prelims.pdf\","
                        + "\"syllabusHash\":\"" + validSha + "\","
                        + "\"markingRules\":{\"totalMarks\":300,\"questionCount\":200,\"officialVerified\":true}}]");
        java.util.List<EveAdminModels.AdminExamItem> list = EveAdminExamModels.parseExamList(arr);
        assertEquals(1, list.size());
        EveAdminModels.AdminExamItem ex = list.get(0);
        assertEquals(validSha, ex.syllabusHash);
        assertEquals("https://tnpsc.gov.in/static_pdf/syllabus/495_Group%20II%20and%20IIA%20prelims.pdf", ex.officialSyllabusUrl);
        assertTrue(ex.markingRules != null && ex.markingRules.officialVerified);
        assertEquals("Verified", EveAdminExamDetailSyllabusTabHelper.resolveOfficialUrlBadge(ex));
    }

    @Test
    public void hybridScopeOptionDoesNotReapplyDepartmentOrInventPattern() throws Exception {
        org.json.JSONObject row = new org.json.JSONObject()
                .put("id", "scope_si").put("displayName", "Rajasthan Police Sub Inspector (SI)")
                .put("boardName", "RPSC").put("boardKey", "rpsc").put("category", "Police & Defence")
                .put("sourceCategory", "scope_option").put("requiresScopeSelection", false)
                .put("portalSeedUrl", "https://rpsc.rajasthan.gov.in/");
        org.json.JSONObject root = new org.json.JSONObject().put("data",
                new org.json.JSONObject().put("matches", new org.json.JSONArray().put(row)));
        EveAdminModels.AiExamSuggestionItem item = EveAdminModels.CatalogSearchResult
                .fromJson("Rajasthan police", root).toSuggestResult().suggestions.get(0);
        assertEquals("Rajasthan Police Sub Inspector (SI)", item.officialName);
        assertEquals("Police & Defence", item.category);
        assertEquals("RPSC", item.conductingBoard);
        assertFalse(item.isVerified);
        assertEquals(0, item.timeLimitMinutes);
        assertEquals(0, item.questionCount);
    }
}
