package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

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
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.admin.EveAdminExamEditorHelper;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAttemptReliabilityTest {

    private Context appContext;
    private File tempDbFile;
    private EveStorage storage;
    private volatile String currentUid = "uid_alice";

    @Before
    public void setUp() throws Exception {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        UserConfig.selectedAccount = 0;
        currentUid = "uid_alice";
        appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE).edit().clear().commit();
        tempDbFile = File.createTempFile("eve_r1_test_", ".db");
        tempDbFile.delete();
        storage = EveStorage.createIsolatedForTest(0, tempDbFile);
    }

    @After
    public void tearDown() {
        if (storage != null) {
            storage.close();
        }
        if (tempDbFile != null && tempDbFile.exists()) {
            tempDbFile.delete();
        }
    }

    private JSONArray sampleAnswers() throws Exception {
        JSONArray arr = new JSONArray();
        JSONObject q0 = new JSONObject();
        q0.put("questionId", "gt1_0");
        q0.put("number", 1);
        q0.put("selected", "B");
        q0.put("timeTakenSeconds", 5);
        arr.put(q0);
        return arr;
    }

    private JSONObject validZeroScoreResponse(String examId, String attemptId) throws Exception {
        return validZeroScoreResponse(examId, attemptId, "cid_default", "cid_default");
    }

    private JSONObject validZeroScoreResponse(String examId, String attemptId, String clientAttemptId, String serverSessionId) throws Exception {
        JSONObject ans0 = new JSONObject();
        ans0.put("questionId", "gt1_0");
        ans0.put("number", 1);
        ans0.put("selected", "");
        ans0.put("correct", "B");
        JSONObject data = new JSONObject();
        data.put("attemptId", attemptId);
        data.put("examId", examId);
        data.put("examName", "Mock Exam");
        data.put("category", "General");
        data.put("displayName", "Alice");
        data.put("score", 0.0);
        data.put("total", 1);
        data.put("correct", 0);
        data.put("wrong", 0);
        data.put("unattempted", 1);
        data.put("counted", 1);
        data.put("replayed", false);
        data.put("clientAttemptId", clientAttemptId);
        data.put("serverSessionId", serverSessionId);
        data.put("answers", new JSONArray().put(ans0));
        JSONObject root = new JSONObject();
        root.put("success", true);
        root.put("data", data);
        return root;
    }

    private EveExamRepository.SubmitOutcome awaitSubmit(
            EveExamRepository repo,
            String attemptKey,
            String clientAttemptId,
            JSONArray answers) throws Exception {
        AtomicReference<EveExamRepository.SubmitOutcome> ref = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        repo.submitAttemptWithStatus(attemptKey, "Mock Exam", "General", clientAttemptId, answers, outcome -> {
            ref.set(outcome);
            latch.countDown();
        });
        long deadline = System.currentTimeMillis() + 5_000L;
        while (latch.getCount() > 0 && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10L);
        }
        assertNotNull("submit callback must fire", ref.get());
        return ref.get();
    }

    @Test
    public void r1a_centralQuestionCountConstantsMatch() {
        assertEquals(1, EveExamModels.MIN_EXAM_QUESTIONS);
        assertEquals(500, EveExamModels.MAX_EXAM_QUESTIONS);
        assertEquals(500, EveAdminExamEditorHelper.MAX_QUESTIONS);
    }

    @Test
    public void r1b_pendingPersistedBeforeTokenAcquisitionAndIncludesExpectedUid() throws Exception {
        AtomicReference<EveExamModels.PendingSubmitRecord> seenBeforeToken = new AtomicReference<>();
        AtomicReference<String> postedBody = new AtomicReference<>();

        EveBackendClient client = new EveBackendClient(
                "https://mock.eve.test",
                (method, url, token, body) -> {
                    postedBody.set(body);
                    try {
                        return new EveBackendClient.HttpResponse(200, validZeroScoreResponse("ex1__gt1", "srv_att_1", "cid_1", "cid_1").toString());
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                });

        EveExamRepository repo = new EveExamRepository(
                client,
                null,
                false,
                cb -> {
                    seenBeforeToken.set(storage.loadPendingSubmitRecord("uid_alice", "ex1__gt1"));
                    cb.onComplete("tok_alice", "");
                },
                storage);
        repo.setOwnerUidProviderForTest(acc -> currentUid);

        EveExamRepository.SubmitOutcome outcome = awaitSubmit(repo, "ex1__gt1", "cid_1", sampleAnswers());

        assertNotNull("pending record MUST be durably persisted BEFORE token provider runs", seenBeforeToken.get());
        assertEquals("uid_alice", seenBeforeToken.get().ownerUid);
        assertEquals("cid_1", seenBeforeToken.get().clientAttemptId);
        assertTrue(outcome.isCompleted());
        assertEquals(0.0, outcome.result.score, 0.0001);
        assertNull("pending must be cleared only after durable result commit",
                storage.loadPendingSubmitRecord("uid_alice", "ex1__gt1"));
        assertEquals(1, storage.loadAttempts().size());

        JSONObject sent = new JSONObject(postedBody.get());
        assertEquals("uid_alice", sent.getString("expectedUid"));
    }

    @Test
    public void r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay() throws Exception {
        EveBackendClient client = new EveBackendClient(
                "https://mock.eve.test",
                (method, url, token, body) -> {
                    throw new IOException("offline");
                });
        EveExamRepository repo = new EveExamRepository(
                client,
                null,
                false,
                cb -> cb.onComplete("tok_" + currentUid, ""),
                storage);
        repo.setOwnerUidProviderForTest(acc -> currentUid);

        EveExamRepository.SubmitOutcome outA = awaitSubmit(repo, "ex1__gt1", "cid_alice", sampleAnswers());
        assertFalse(outA.isCompleted());
        assertTrue(outA.savedLocally);
        assertEquals(EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, outA.state);

        // Save Alice's owner-scoped draft too
        SharedPreferences prefs = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        String aliceDraftKey = EveExamRepository.buildDraftPrefsKey("uid_alice", "ex1__gt1");
        prefs.edit().putString(aliceDraftKey, new JSONObject().put("ownerUid", "uid_alice").put("clientAttemptId", "cid_alice").toString()).commit();

        // Switch account to Bob -> calls clearUserData()
        currentUid = "uid_bob";
        repo.onAccountChanged();

        // Bob sees ZERO pending submits and cannot see Alice's pending or draft
        assertEquals(0, repo.getPendingSubmitCount());
        assertNull(repo.getPendingSubmitRecord("ex1__gt1"));
        assertTrue(prefs.contains(aliceDraftKey));

        // Switch back to Alice -> her pending record survived clearUserData()!
        currentUid = "uid_alice";
        assertEquals(1, repo.getPendingSubmitCount());
        EveExamModels.PendingSubmitRecord recovered = repo.getPendingSubmitRecord("ex1__gt1");
        assertNotNull(recovered);
        assertEquals("cid_alice", recovered.clientAttemptId);
    }

    @Test
    public void r1b_accountSwitchDuringTokenRefreshAbortsSubmissionWithoutWrongToken() throws Exception {
        AtomicInteger postCount = new AtomicInteger(0);
        EveBackendClient client = new EveBackendClient(
                "https://mock.eve.test",
                (method, url, token, body) -> {
                    postCount.incrementAndGet();
                    throw new IOException("should not be called");
                });
        EveExamRepository repo = new EveExamRepository(
                client,
                null,
                false,
                cb -> {
                    // Simulate switching from Alice to Bob mid-token-refresh
                    currentUid = "uid_bob";
                    cb.onComplete("tok_bob", "");
                },
                storage);
        repo.setOwnerUidProviderForTest(acc -> currentUid);

        EveExamRepository.SubmitOutcome out = awaitSubmit(repo, "ex1__gt1", "cid_switch", sampleAnswers());
        assertEquals(0, postCount.get());
        assertTrue(out.savedLocally);
        assertEquals(EveExamModels.PendingSubmitState.AUTH_REQUIRED, out.state);
        assertNotNull("Alice's pending must remain intact", storage.loadPendingSubmitRecord("uid_alice", "ex1__gt1"));
    }

    @Test
    public void r1b_sameSlotAccountSwitchDuringHttpPostPreservesPendingAndDoesNotLeakResult() throws Exception {
        EveBackendClient client = new EveBackendClient(
                "https://mock.eve.test",
                (method, url, token, body) -> {
                    // Simulate switching the same slot from Alice to Bob AFTER HTTP POST sent but BEFORE response saved
                    currentUid = "uid_bob";
                    try {
                        return new EveBackendClient.HttpResponse(200, validZeroScoreResponse("ex1__gt1", "srv_att_leak_guard", "cid_mid_post", "cid_mid_post").toString());
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                });
        EveExamRepository repo = new EveExamRepository(
                client,
                null,
                false,
                cb -> cb.onComplete("tok_alice", ""),
                storage);
        repo.setOwnerUidProviderForTest(acc -> currentUid);

        EveExamRepository.SubmitOutcome out = awaitSubmit(repo, "ex1__gt1", "cid_mid_post", sampleAnswers());
        assertEquals(EveExamModels.PendingSubmitState.AUTH_REQUIRED, out.state);
        assertFalse(out.isCompleted());
        assertEquals("Alice's result MUST NOT be written into Bob's active eve_attempts table",
                0, storage.loadAttempts().size());
        assertNotNull("Alice's owner-bound pending record MUST remain preserved for idempotent recovery",
                storage.loadPendingSubmitRecord("uid_alice", "ex1__gt1"));
    }

    @Test
    public void r1b_legacyUnboundPendingRecordIsQuarantinedNotAssigned() throws Exception {
        // Legacy v1 pending without expectedUid
        storage.savePendingSubmit("ex1__legacy", new JSONObject()
                .put("examId", "ex1__legacy")
                .put("clientAttemptId", "cid_legacy")
                .put("answers", sampleAnswers())
                .toString());

        EveBackendClient client = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("must not auto-replay unbound legacy pending");
        });
        EveExamRepository repo = new EveExamRepository(client, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> "uid_bob");

        assertEquals(0, repo.getPendingSubmitCount());
        assertEquals(1, repo.getQuarantinedLegacyPendingCount());
        assertNull(repo.getPendingSubmitRecord("ex1__legacy"));
    }

    @Test
    public void r1b_errorClassificationAndRetryAfterHeader() throws Exception {
        assertEquals(120_000L, EveBackendClient.parseRetryAfterMs("120"));
        assertEquals(0L, EveBackendClient.parseRetryAfterMs("-5"));

        // HTTP 429 with Retry-After -> RETRYABLE_FAILURE respecting Retry-After
        EveBackendClient c429 = new EveBackendClient(
                "https://mock.eve.test",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(429, "{\"error\":\"Slow down\"}", 120_000L));
        EveExamRepository repo429 = new EveExamRepository(c429, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo429.setOwnerUidProviderForTest(acc -> "uid_alice");
        EveExamRepository.SubmitOutcome out429 = awaitSubmit(repo429, "ex__429", "cid_429", sampleAnswers());
        assertEquals(EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, out429.state);
        assertTrue(out429.retryAfterMs >= 120_000L);
        assertTrue(out429.savedLocally);

        // HTTP 409 -> NON_RETRYABLE_REJECTED
        EveBackendClient c409 = new EveBackendClient(
                "https://mock.eve.test",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(409, "{\"error\":\"No active session\"}"));
        EveExamRepository repo409 = new EveExamRepository(c409, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo409.setOwnerUidProviderForTest(acc -> "uid_alice");
        EveExamRepository.SubmitOutcome out409 = awaitSubmit(repo409, "ex__409", "cid_409", sampleAnswers());
        assertEquals(EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED, out409.state);
        assertTrue(out409.savedLocally);
    }

    @Test
    public void r1c_malformedResponsePreservesPendingAndNeverClearsNewerPendingRecord() throws Exception {
        // Malformed HTTP 200 (missing score) keeps pending intact!
        EveBackendClient badRespClient = new EveBackendClient(
                "https://mock.eve.test",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"attemptId\":\"a1\"}}"));
        EveExamRepository repo = new EveExamRepository(badRespClient, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> "uid_alice");
        EveExamRepository.SubmitOutcome out = awaitSubmit(repo, "ex__bad", "cid_bad", sampleAnswers());
        assertFalse(out.isCompleted());
        assertEquals(EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, out.state);
        assertNotNull("pending MUST remain intact on malformed success response",
                storage.loadPendingSubmitRecord("uid_alice", "ex__bad"));

        // Newer pending with same exam key must NOT be cleared by older clientAttemptId
        EveExamModels.PendingSubmitRecord newer = new EveExamModels.PendingSubmitRecord(
                "uid_alice",
                "ex__same",
                "cid_newer",
                EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                0, 0L, 0, "", 100L, 100L,
                new JSONObject().put("examId", "ex__same").put("clientAttemptId", "cid_newer").toString());
        assertTrue(storage.savePendingSubmitRecord(newer));

        EveExamModels.AttemptResult olderResult = EveExamRepository.parseAttemptResult(
                validZeroScoreResponse("ex__same", "att_older").getJSONObject("data"),
                "ex__same", "Exam", "General", "Alice");
        assertTrue(storage.commitAttemptResultAndClearPending(
                olderResult, null, "uid_alice", "ex__same", "cid_older"));
        EveExamModels.PendingSubmitRecord stillThere = storage.loadPendingSubmitRecord("uid_alice", "ex__same");
        assertNotNull("newer pending record must NOT be deleted by older cid", stillThere);
        assertEquals("cid_newer", stillThere.clientAttemptId);
    }

    @Test
    public void r1c_closedStorageReportsDurableWriteFailureHonestly() throws Exception {
        storage.close();
        EveBackendClient client = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("must not send when durable write fails");
        });
        EveExamRepository repo = new EveExamRepository(client, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> "uid_alice");
        EveExamRepository.SubmitOutcome out = awaitSubmit(repo, "ex__closed", "cid_closed", sampleAnswers());
        assertFalse("must report savedLocally=false on DB failure", out.savedLocally);
        assertFalse(out.isCompleted());
    }

    @Test
    public void r2_explicitZeroRemainingAndOfflineReopenAndClockBounds() throws Exception {
        // Explicit 0 remaining MUST stay 0 (NOT replaced with timeLimitSeconds!)
        JSONObject expiredJson = new JSONObject()
                .put("clientAttemptId", "cid_exp")
                .put("startedAt", 1000L)
                .put("timeLimitSeconds", 3600)
                .put("remainingSeconds", 0)
                .put("questions", new JSONArray());
        EveExamModels.StartAttemptResult parsedExpired = EveExamRepository.parseStartAttemptResult(expiredJson, "ex1");
        assertTrue(parsedExpired.hasRemainingSeconds);
        assertEquals(0, parsedExpired.remainingSeconds);
        assertEquals(0, EveTestPlayerFragment.resolveInitialRemainingSeconds(
                parsedExpired.timeLimitSeconds, parsedExpired.remainingSeconds, parsedExpired.hasRemainingSeconds));

        // Missing remainingSeconds falls back to timeLimitSeconds
        JSONObject missingRemJson = new JSONObject()
                .put("clientAttemptId", "cid_miss")
                .put("startedAt", 1000L)
                .put("timeLimitSeconds", 1800)
                .put("questions", new JSONArray());
        EveExamModels.StartAttemptResult parsedMissing = EveExamRepository.parseStartAttemptResult(missingRemJson, "ex1");
        assertFalse(parsedMissing.hasRemainingSeconds);
        assertEquals(1800, EveTestPlayerFragment.resolveInitialRemainingSeconds(
                parsedMissing.timeLimitSeconds, parsedMissing.remainingSeconds, parsedMissing.hasRemainingSeconds));

        // Untimed mode stays 0
        assertEquals(0, EveTestPlayerFragment.resolveInitialRemainingSeconds(0, 0, true));

        // Same-boot monotonic delta
        assertEquals(540, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 600, 10_000L, 70_000L, 1_000_000L, 1_000_000L));
        // Reboot fallback (nowElapsed < savedElapsed) uses wall clock delta
        assertEquals(500, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 600, 500_000L, 2_000L, 1_000_000L, 1_100_000L));
        // Reboot + backward wall-clock jump with unknown boot continuity locks conservatively to 0
        // (never grants free time when downtime cannot be verified).
        assertEquals(0, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 300, 500_000L, 2_000L, 2_000_000L, 1_000_000L));

        // Offline reopen reuses stable clientAttemptId and conservative remaining time
        JSONObject offlineBundle = new JSONObject()
                .put("attemptKey", "ex_off__gt_off")
                .put("sourceExamId", "ex_off")
                .put("generatedTestId", "gt_off")
                .put("timeLimitSeconds", 1200)
                .put("omrFifthOptionEnabled", false)
                .put("questions", new JSONArray().put(new JSONObject()
                        .put("id", "gt_off_0")
                        .put("questionText", "Offline Q")
                        .put("optionA", "A").put("optionB", "B").put("optionC", "C").put("optionD", "D")));
        storage.saveOfflineTest("ex_off__gt_off", offlineBundle.toString());

        EveBackendClient dummy = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("offline");
        });
        EveExamRepository repo = new EveExamRepository(dummy, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> "uid_alice");

        long nowWall = System.currentTimeMillis();
        String draftKey = EveExamRepository.buildDraftPrefsKey("uid_alice", "ex_off__gt_off");
        appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE).edit()
                .putString(draftKey, new JSONObject()
                        .put("ownerUid", "uid_alice")
                        .put("clientAttemptId", "offline_stable_42")
                        .put("timeLimitSeconds", 1200)
                        .put("remainingSeconds", 450)
                        .put("savedAtElapsedMs", 0L)
                        .put("savedAtWallMs", nowWall - 50_000L)
                        .put("offlineAttemptMode", true)
                        .toString())
                .commit();

        EveExamModels.StartAttemptResult reopened = repo.loadOfflineStartResult("ex_off__gt_off", "ex_off", "gt_off");
        assertNotNull(reopened);
        assertEquals("offline_stable_42", reopened.clientAttemptId);
        assertTrue("reopened offline remaining time must be <= 405s, not reset to 1200s",
                reopened.remainingSeconds <= 405 && reopened.remainingSeconds >= 390);
        assertNotEquals(1200, reopened.remainingSeconds);
    }

    @Test
    public void dotA_injectedCommitFailureRollsBackAndPreservesPendingAndAttempt() throws Exception {
        EveExamModels.PendingSubmitRecord rec = new EveExamModels.PendingSubmitRecord(
                "uid_alice",
                "ex__commitfail",
                "cid_cf",
                EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                0, 0L, 0, "", 10L, 10L,
                new JSONObject().put("examId", "ex__commitfail").put("clientAttemptId", "cid_cf").toString());
        assertTrue(storage.savePendingSubmitRecordIfAbsent(rec));

        EveExamModels.AttemptResult res = EveExamRepository.parseAttemptResult(
                validZeroScoreResponse("ex__commitfail", "att_cf").getJSONObject("data"),
                "ex__commitfail", "Exam", "General", "Alice");

        storage.setCommitHooksForTest(null, new RuntimeException("simulated SQLite COMMIT failure"));
        try {
            assertFalse("commitAttemptResultAndClearPending MUST return false when COMMIT fails",
                    storage.commitAttemptResultAndClearPending(res, null, "uid_alice", "ex__commitfail", "cid_cf"));
            assertFalse("upsertAttemptChecked MUST return false when COMMIT fails",
                    storage.upsertAttemptChecked(res, null));
        } finally {
            storage.setCommitHooksForTest(null, null);
        }
        assertEquals("rolled back commit must persist 0 attempts", 0, storage.loadAttempts().size());
        assertNotNull("pending MUST remain recoverable after COMMIT failure",
                storage.loadPendingSubmitRecord("uid_alice", "ex__commitfail", "cid_cf"));
    }

    @Test
    public void dotA_validateAuthoritativeSubmitDataEnforcesCompleteContract() throws Exception {
        JSONObject valid = validZeroScoreResponse("ex1", "att_1").getJSONObject("data");
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(valid, "ex1"));

        // Valid negative score under negative marking rules is accepted
        JSONObject neg = new JSONObject(valid.toString());
        neg.put("score", -0.25);
        neg.put("wrong", 1);
        neg.put("unattempted", 0);
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(neg, "ex1"));

        // Missing examId rejected
        JSONObject noExam = new JSONObject(valid.toString());
        noExam.remove("examId");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(noExam, "ex1"));

        // Wrong examId rejected
        JSONObject wrongExam = new JSONObject(valid.toString());
        wrongExam.put("examId", "ex_other");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(wrongExam, "ex1"));

        // Missing total rejected
        JSONObject noTotal = new JSONObject(valid.toString());
        noTotal.remove("total");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(noTotal, "ex1"));

        // Inconsistent breakdown rejected
        JSONObject badCounts = new JSONObject(valid.toString());
        badCounts.put("correct", 1);
        badCounts.put("wrong", 1);
        badCounts.put("unattempted", 0);
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(badCounts, "ex1"));

        // Missing answers array rejected
        JSONObject noAnswers = new JSONObject(valid.toString());
        noAnswers.remove("answers");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(noAnswers, "ex1"));

        // Empty answers when total=1 rejected
        JSONObject emptyAnswers = new JSONObject(valid.toString());
        emptyAnswers.put("answers", new JSONArray());
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(emptyAnswers, "ex1"));
    }

    @Test
    public void dotA_clearLocalDraftIfMatchingRejectsEmptyMalformedAndMismatched() throws Exception {
        EveBackendClient dummy = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("unused");
        });
        EveExamRepository repo = new EveExamRepository(dummy, null, false, cb -> cb.onComplete("tok", ""), storage);
        SharedPreferences prefs = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        String key = EveExamRepository.buildDraftPrefsKey("uid_alice", "ex_draft");

        // Malformed draft must be preserved (quarantined), NOT deleted
        prefs.edit().putString(key, "{not-valid-json").commit();
        assertFalse(repo.clearLocalDraftIfMatching("uid_alice", "ex_draft", "cid_1"));
        assertTrue(prefs.contains(key));

        // Unbound draft missing clientAttemptId must NOT be deleted
        prefs.edit().putString(key, new JSONObject().put("ownerUid", "uid_alice").toString()).commit();
        assertFalse(repo.clearLocalDraftIfMatching("uid_alice", "ex_draft", "cid_1"));
        assertTrue(prefs.contains(key));

        // Empty identity arguments must return false without deleting
        prefs.edit().putString(key, new JSONObject().put("ownerUid", "uid_alice").put("clientAttemptId", "cid_2").toString()).commit();
        assertFalse(repo.clearLocalDraftIfMatching("", "ex_draft", "cid_2"));
        assertFalse(repo.clearLocalDraftIfMatching("uid_alice", "", "cid_2"));
        assertFalse(repo.clearLocalDraftIfMatching("uid_alice", "ex_draft", ""));
        assertFalse(repo.clearLocalDraftIfMatching("uid_alice", "ex_draft", "cid_1"));
        assertTrue(prefs.contains(key));

        // Exact matching owner + attemptKey + cid deletes cleanly
        assertTrue(repo.clearLocalDraftIfMatching("uid_alice", "ex_draft", "cid_2"));
        assertFalse(prefs.contains(key));
    }

    @Test
    public void dotB_concurrentDistinctPendingIdsAndCasPreventOverwrite() throws Exception {
        EveExamModels.PendingSubmitRecord rec1 = new EveExamModels.PendingSubmitRecord(
                "uid_alice", "ex_multi", "cid_1",
                EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                0, 0L, 0, "", 10L, 10L,
                new JSONObject().put("examId", "ex_multi").put("clientAttemptId", "cid_1").toString());
        EveExamModels.PendingSubmitRecord rec2 = new EveExamModels.PendingSubmitRecord(
                "uid_alice", "ex_multi", "cid_2",
                EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                0, 0L, 0, "", 20L, 20L,
                new JSONObject().put("examId", "ex_multi").put("clientAttemptId", "cid_2").toString());

        assertTrue(storage.savePendingSubmitRecordIfAbsent(rec1));
        assertTrue(storage.savePendingSubmitRecordIfAbsent(rec2));

        List<EveExamModels.PendingSubmitRecord> both =
                storage.listPendingSubmitRecordsForOwnerAndAttempt("uid_alice", "ex_multi");
        assertEquals("both distinct pending records for same exam MUST survive", 2, both.size());

        // Atomic CAS transition advances rec1; stale second CAS update against old rec1 fails cleanly
        EveExamModels.PendingSubmitRecord rec1Next = rec1.withState(
                EveExamModels.PendingSubmitState.SUBMITTING, 0, 0L, 0, "", 15L);
        assertTrue(storage.updatePendingSubmitRecordIfMatching(rec1, rec1Next));
        EveExamModels.PendingSubmitRecord staleOverwrite = rec1.withState(
                EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, 1, 999L, 500, "stale", 16L);
        assertFalse("stale CAS callback must NOT overwrite newer state",
                storage.updatePendingSubmitRecordIfMatching(rec1, staleOverwrite));
        assertEquals(EveExamModels.PendingSubmitState.SUBMITTING,
                storage.loadPendingSubmitRecord("uid_alice", "ex_multi", "cid_1").state);

        // Deleting cid_1 must NOT remove cid_2
        assertTrue(storage.deletePendingSubmitIfMatching("uid_alice", "ex_multi", "cid_1"));
        assertNull(storage.loadPendingSubmitRecord("uid_alice", "ex_multi", "cid_1"));
        assertNotNull(storage.loadPendingSubmitRecord("uid_alice", "ex_multi", "cid_2"));
    }

    @Test
    public void dotB_sameSlotSwitchInsideDbCommitRollsBackAndSuppressesStaleResult() throws Exception {
        EveBackendClient client = new EveBackendClient(
                "https://mock.eve.test",
                (m, u, t, b) -> {
                    try {
                        return new EveBackendClient.HttpResponse(200, validZeroScoreResponse("ex__txrace", "att_txrace", "cid_txrace", "cid_txrace").toString());
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                });
        EveExamRepository repo = new EveExamRepository(client, null, false, cb -> cb.onComplete("tok_alice", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> currentUid);
        storage.setCommitHooksForTest(() -> currentUid = "uid_bob", null);
        try {
            EveExamRepository.SubmitOutcome out = awaitSubmit(repo, "ex__txrace", "cid_txrace", sampleAnswers());
            assertEquals(EveExamModels.PendingSubmitState.AUTH_REQUIRED, out.state);
            assertNull("stale student's AttemptResult MUST NOT be delivered to UI after switch", out.result);
            assertEquals("transaction MUST roll back when owner changes inside dbLock", 0, storage.loadAttempts().size());
            assertNotNull("Alice's pending MUST remain intact",
                    storage.loadPendingSubmitRecord("uid_alice", "ex__txrace", "cid_txrace"));
        } finally {
            storage.setCommitHooksForTest(null, null);
        }
    }

    @Test
    public void dotB_realAuthManagerTokenCacheRejectsMissingOrMismatchedSubjectAndStaleGeneration() throws Exception {
        org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        SharedPreferences prefs = appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        String scope = "slot_0_test";

        // 1. Persisted v2 token with NO subject UID -> MUST fail closed on reload
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "tok_missing_uid")
                .putLong("student_jwt_exp_v2_" + scope, System.currentTimeMillis() + 600_000L)
                .commit();
        auth.evictMemoryTokenCacheForTest(scope);
        assertNull("persisted token without subject UID must NOT be reconstructed from current slot",
                auth.readValidStudentTokenForIdentity(0, scope, "12345", 0L));

        // 2. Persisted v2 token whose UID belongs to ANOTHER user -> MUST fail closed
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "tok_wrong_uid")
                .putLong("student_jwt_exp_v2_" + scope, System.currentTimeMillis() + 600_000L)
                .putString("student_jwt_uid_v2_" + scope, "tg:99999")
                .commit();
        auth.evictMemoryTokenCacheForTest(scope);
        assertNull("persisted token with mismatched subject UID must be rejected",
                auth.readValidStudentTokenForIdentity(0, scope, "12345", 0L));

        // 2b. Legacy v1 token MUST be rejected and removed on reload
        prefs.edit()
                .clear()
                .putString("student_jwt_v1_" + scope, "tok_legacy_v1")
                .putLong("student_jwt_exp_v1_" + scope, System.currentTimeMillis() + 600_000L)
                .putString("student_jwt_uid_v1_" + scope, "tg:12345")
                .commit();
        auth.evictMemoryTokenCacheForTest(scope);
        assertNull("legacy v1 token must be rejected", auth.readValidStudentTokenForIdentity(0, scope, "12345", 0L));
        assertFalse("legacy v1 key must be cleared", prefs.contains("student_jwt_v1_" + scope));

        // 3. Matching v2 subject UID reloads cleanly from SharedPreferences
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "tok_right_uid")
                .putLong("student_jwt_exp_v2_" + scope, System.currentTimeMillis() + 600_000L)
                .putString("student_jwt_uid_v2_" + scope, "tg:12345")
                .commit();
        auth.evictMemoryTokenCacheForTest(scope);
        assertEquals("tok_right_uid", auth.readValidStudentTokenForIdentity(0, scope, "12345", 0L));

        // 4. saveStudentTokenRecordForIdentity rejects mismatched resp.uid and bumped generation
        long gen = auth.getAccountGeneration(0);
        EveBackendClient.StudentSessionResponse wrongResp =
                new EveBackendClient.StudentSessionResponse(
                        "tok_bad", "tg:other", "other", "Other", System.currentTimeMillis() + 600_000L, 600L);
        assertFalse(auth.saveStudentTokenRecordForIdentity(0, scope, "12345", gen, wrongResp));
        auth.bumpAccountGeneration(0);
        EveBackendClient.StudentSessionResponse rightResp =
                new EveBackendClient.StudentSessionResponse(
                        "tok_late", "tg:12345", "12345", "Alice", System.currentTimeMillis() + 600_000L, 600L);
        assertFalse(auth.saveStudentTokenRecordForIdentity(0, scope, "12345", gen, rightResp));
    }

    @Test
    public void dotB_singleRecordRecoveryAndFailedInitialSaveZeroNetworkPosts() throws Exception {
        AtomicInteger postCount = new AtomicInteger(0);
        EveBackendClient client = new EveBackendClient(
                "https://mock.eve.test",
                (m, u, t, b) -> {
                    postCount.incrementAndGet();
                    try {
                        return new EveBackendClient.HttpResponse(200, validZeroScoreResponse("ex__rec1", "att_rec1", "cid_rec1", "cid_rec1").toString());
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                });
        EveExamRepository repo = new EveExamRepository(client, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> currentUid);

        // Missing record MUST return NOT_FOUND (never COMPLETED!)
        AtomicReference<EveExamRepository.RecoveryOutcome> notFoundRef = new AtomicReference<>();
        CountDownLatch l1 = new CountDownLatch(1);
        repo.recoverSinglePendingSubmit(0, "uid_alice", repo.resolveAccountGeneration(0), storage, "ex__missing", "cid_missing", true, o -> {
            notFoundRef.set(o);
            l1.countDown();
        });
        long d1 = System.currentTimeMillis() + 5_000L;
        while (l1.getCount() > 0 && System.currentTimeMillis() < d1) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10L);
        }
        assertEquals(EveExamRepository.RecoveryStatus.NOT_FOUND, notFoundRef.get().status);
        assertFalse(notFoundRef.get().isCompleted());

        // Seed two distinct pending records; recovering rec1 leaves rec2 untouched!
        EveExamModels.PendingSubmitRecord rec1 = new EveExamModels.PendingSubmitRecord(
                "uid_alice", "ex__rec1", "cid_rec1",
                EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                1, 0L, 503, "down", 10L, 10L,
                new JSONObject().put("examId", "ex__rec1").put("clientAttemptId", "cid_rec1").put("expectedUid", "uid_alice").put("answers", sampleAnswers()).toString());
        EveExamModels.PendingSubmitRecord rec2 = new EveExamModels.PendingSubmitRecord(
                "uid_alice", "ex__rec2", "cid_rec2",
                EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                1, 0L, 503, "down", 10L, 10L,
                new JSONObject().put("examId", "ex__rec2").put("clientAttemptId", "cid_rec2").put("expectedUid", "uid_alice").put("answers", sampleAnswers()).toString());
        assertTrue(storage.savePendingSubmitRecordIfAbsent(rec1));
        assertTrue(storage.savePendingSubmitRecordIfAbsent(rec2));

        AtomicReference<EveExamRepository.RecoveryOutcome> okRef = new AtomicReference<>();
        CountDownLatch l2 = new CountDownLatch(1);
        repo.recoverSinglePendingSubmit(0, "uid_alice", repo.resolveAccountGeneration(0), storage, "ex__rec1", "cid_rec1", true, o -> {
            okRef.set(o);
            l2.countDown();
        });
        long d2 = System.currentTimeMillis() + 5_000L;
        while (l2.getCount() > 0 && System.currentTimeMillis() < d2) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10L);
        }
        assertEquals(EveExamRepository.RecoveryStatus.COMPLETED, okRef.get().status);
        assertEquals(1, postCount.get());
        assertNull(storage.loadPendingSubmitRecord("uid_alice", "ex__rec1", "cid_rec1"));
        assertNotNull("unrelated pending record MUST stay untouched",
                storage.loadPendingSubmitRecord("uid_alice", "ex__rec2", "cid_rec2"));

        // preservePendingSubmits=true (admin portal lock) keeps rec2; false (explicit sign-out) wipes all
        repo.clearCacheOnSignOut(true);
        assertNotNull("admin lock must preserve student pending submits",
                storage.loadPendingSubmitRecord("uid_alice", "ex__rec2", "cid_rec2"));
        repo.clearCacheOnSignOut(false);
        assertNull(storage.loadPendingSubmitRecord("uid_alice", "ex__rec2", "cid_rec2"));

        // Failed initial persistence MUST make ZERO network POSTs
        storage.close();
        postCount.set(0);
        EveExamRepository.SubmitOutcome closedOut = awaitSubmit(repo, "ex__zero", "cid_zero", sampleAnswers());
        assertFalse(closedOut.savedLocally);
        assertEquals("failed initial save MUST perform 0 network POSTs", 0, postCount.get());
    }

    @Test
    public void dotC_rebootWithHigherUptimeAndBackwardClockLocksConservatively() {
        // Reboot (bootCount 1 -> 2) with HIGHER uptime (50s -> 120s) + forward wall delta (300s):
        // MUST subtract wall delta (300s), NEVER trust uptime delta (70s)!
        assertEquals(300, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 600, 50_000L, 120_000L, 1_000_000L, 1_300_000L, 1, 2));

        // Reboot (bootCount 1 -> 2) + backward wall clock: MUST lock conservatively to 0
        assertEquals(0, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 450, 50_000L, 120_000L, 2_000_000L, 1_000_000L, 1, 2));

        // Same boot (bootCount 1 == 1) + forward monotonic elapsed (60s) with backward wall clock:
        // trusts monotonic elapsedRealtime safely on verified same boot!
        assertEquals(540, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 600, 10_000L, 70_000L, 2_000_000L, 1_000_000L, 1, 1));

        // Unknown boot count (-1) + backward wall clock + higher uptime: MUST lock to 0
        assertEquals(0, EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                600, 450, 50_000L, 120_000L, 2_000_000L, 1_000_000L, -1, -1));
    }

    @Test
    public void r1_freshAndReplayContractStrictValidation() throws Exception {
        JSONObject validFresh = new JSONObject()
                .put("attemptId", "att_fresh_1")
                .put("examId", "ex__t1")
                .put("score", -0.5)
                .put("total", 2)
                .put("correct", 0)
                .put("wrong", 1)
                .put("unattempted", 1)
                .put("replayed", false)
                .put("answers", new JSONArray()
                        .put(new JSONObject().put("questionId", "q1").put("selected", "A"))
                        .put(new JSONObject().put("questionId", "q2").put("selected", "")));
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(validFresh, "ex__t1"));

        JSONObject validZero = new JSONObject(validFresh.toString()).put("score", 0);
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(validZero, "ex__t1"));

        JSONObject missingExamId = new JSONObject(validFresh.toString());
        missingExamId.remove("examId");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(missingExamId, "ex__t1"));

        JSONObject fractionalTotal = new JSONObject(validFresh.toString()).put("total", 2.5);
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(fractionalTotal, "ex__t1"));

        JSONObject boolScore = new JSONObject(validFresh.toString()).put("score", true);
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(boolScore, "ex__t1"));

        JSONObject stringScore = new JSONObject(validFresh.toString()).put("score", "1.0");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(stringScore, "ex__t1"));
    }

    @Test
    public void r2_nativeDriverChecksStepStatusHandlesBusyAndUncertainRollback() throws Exception {
        final AtomicInteger disposedCount = new AtomicInteger(0);
        final AtomicInteger preparedCount = new AtomicInteger(0);
        final List<String> ops = new ArrayList<>();
        final AtomicReference<java.util.function.Function<String, Integer>> stepFn =
                new AtomicReference<>(sql -> EveStorage.NATIVE_STEP_DONE);

        EveStorage.NativeDbAdapter adapter = new EveStorage.NativeDbAdapter() {
            @Override
            public EveStorage.NativeStmt prepare(String sql) {
                preparedCount.incrementAndGet();
                ops.add(sql);
                return new EveStorage.NativeStmt() {
                    @Override public void bindNull(int index) {}
                    @Override public void bindInteger(int index, int value) {}
                    @Override public void bindLong(int index, long value) {}
                    @Override public void bindDouble(int index, double value) {}
                    @Override public void bindString(int index, String value) {}
                    @Override public int step() { return stepFn.get().apply(sql); }
                    @Override public void dispose() { disposedCount.incrementAndGet(); }
                };
            }
            @Override public int queryInt(String sql, Object... args) { return 0; }
            @Override public String queryString(String sql, Object... args) { return null; }
            @Override public <T> List<T> queryRows(String sql, Object[] args, EveStorage.RowMapper<T> mapper) {
                return java.util.Collections.emptyList();
            }
            @Override public void close() {}
        };

        // 1. BEGIN returning BUSY fails closed (no false success)
        EveStorage s1 = EveStorage.createForNativeAdapterTest(0, adapter);
        stepFn.set(sql -> sql.startsWith("BEGIN") ? EveStorage.NATIVE_STEP_BUSY : EveStorage.NATIVE_STEP_DONE);
        assertFalse(s1.upsertAttemptChecked(makeResult("att_n1", "ex__n1"), null));
        assertEquals(preparedCount.get(), disposedCount.get());

        // 2. COMMIT returning BUSY fails closed and invokes checked ROLLBACK
        ops.clear();
        EveStorage s2 = EveStorage.createForNativeAdapterTest(0, adapter);
        stepFn.set(sql -> "COMMIT".equals(sql) ? EveStorage.NATIVE_STEP_BUSY : EveStorage.NATIVE_STEP_DONE);
        assertFalse(s2.upsertAttemptChecked(makeResult("att_n2", "ex__n2"), null));
        assertTrue("ROLLBACK must run after failed COMMIT", ops.contains("ROLLBACK"));
        assertEquals(preparedCount.get(), disposedCount.get());

        // 3. COMMIT BUSY + ROLLBACK BUSY marks uncertain outcome -> subsequent write fails closed
        EveStorage s3 = EveStorage.createForNativeAdapterTest(0, adapter);
        stepFn.set(sql -> ("COMMIT".equals(sql) || "ROLLBACK".equals(sql))
                ? EveStorage.NATIVE_STEP_BUSY
                : EveStorage.NATIVE_STEP_DONE);
        assertFalse(s3.upsertAttemptChecked(makeResult("att_n3", "ex__n3"), null));
        ops.clear();
        stepFn.set(sql -> EveStorage.NATIVE_STEP_DONE);
        assertFalse("subsequent write must fail closed after uncertain rollback",
                s3.upsertAttemptChecked(makeResult("att_n3b", "ex__n3b"), null));
        assertTrue("uncertain state must block new BEGIN", ops.isEmpty());
        assertEquals(preparedCount.get(), disposedCount.get());

        // 4. Transient BUSY once on DML then DONE MUST execute genuinely on a background worker thread
        final AtomicInteger dmlTries = new AtomicInteger(0);
        EveStorage s4 = EveStorage.createForNativeAdapterTest(0, adapter);
        stepFn.set(sql -> {
            if (sql.contains("INSERT OR REPLACE INTO eve_kv_cache") && dmlTries.getAndIncrement() == 0) {
                return EveStorage.NATIVE_STEP_BUSY;
            }
            return EveStorage.NATIVE_STEP_DONE;
        });
        final AtomicReference<Boolean> transientOk = new AtomicReference<>(false);
        final AtomicReference<Thread> workerThreadRef = new AtomicReference<>();
        final CountDownLatch workerLatch = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            workerThreadRef.set(Thread.currentThread());
            transientOk.set(s4.saveKvCacheChecked("k_transient", "v_ok", false));
            workerLatch.countDown();
        }, "eve_r1_busy_worker");
        worker.start();
        assertTrue(workerLatch.await(5, TimeUnit.SECONDS));
        assertTrue("worker thread must not be main thread", workerThreadRef.get() != Thread.currentThread());
        assertTrue("transient BUSY off-main must retry and succeed", Boolean.TRUE.equals(transientOk.get()));
        assertEquals(2, dmlTries.get());
        assertEquals(preparedCount.get(), disposedCount.get());

        // 5. Permanent BUSY on DML fails closed after bounded retries
        final AtomicInteger permDmlTries = new AtomicInteger(0);
        EveStorage s5 = EveStorage.createForNativeAdapterTest(0, adapter);
        stepFn.set(sql -> {
            if (sql.contains("INSERT OR REPLACE INTO eve_kv_cache")) {
                permDmlTries.incrementAndGet();
                return EveStorage.NATIVE_STEP_BUSY;
            }
            return EveStorage.NATIVE_STEP_DONE;
        });
        final AtomicReference<Boolean> permOk = new AtomicReference<>(true);
        final CountDownLatch permLatch = new CountDownLatch(1);
        new Thread(() -> {
            permOk.set(s5.saveKvCacheChecked("k_perm_busy", "v_fail", false));
            permLatch.countDown();
        }, "eve_r1_perm_busy_worker").start();
        assertTrue(permLatch.await(5, TimeUnit.SECONDS));
        assertFalse("permanent BUSY must fail closed", Boolean.TRUE.equals(permOk.get()));
        assertTrue("bounded retries must stop", permDmlTries.get() >= 2 && permDmlTries.get() <= 6);
        assertEquals(preparedCount.get(), disposedCount.get());
    }

    @Test
    public void r3_exactAuthoritativeIdentityCountsZeroTotalAndMalformedAnswers() throws Exception {
        JSONObject valid = validZeroScoreResponse("ex__r3", "att_r3", "cid_r3", "sess_r3").getJSONObject("data");
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(valid, "ex__r3", "cid_r3", "sess_r3"));

        // Wrong clientAttemptId / missing clientAttemptId
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(
                new JSONObject(valid.toString()).put("clientAttemptId", "cid_wrong"), "ex__r3", "cid_r3", "sess_r3"));
        JSONObject noCid = new JSONObject(valid.toString());
        noCid.remove("clientAttemptId");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(noCid, "ex__r3", "cid_r3", "sess_r3"));

        // Wrong serverSessionId / missing serverSessionId
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(
                new JSONObject(valid.toString()).put("serverSessionId", "sess_wrong"), "ex__r3", "cid_r3", "sess_r3"));
        JSONObject noSess = new JSONObject(valid.toString());
        noSess.remove("serverSessionId");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(noSess, "ex__r3", "cid_r3", "sess_r3"));

        // Missing breakdown (required, not optional)
        JSONObject noCorrect = new JSONObject(valid.toString());
        noCorrect.remove("correct");
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(noCorrect, "ex__r3", "cid_r3", "sess_r3"));

        // total == 0 with non-empty answers MUST fail
        JSONObject zeroMismatch = new JSONObject(valid.toString())
                .put("total", 0).put("correct", 0).put("wrong", 0).put("unattempted", 0);
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(zeroMismatch, "ex__r3", "cid_r3", "sess_r3"));

        // total == 0 with empty answers array passes
        JSONObject zeroOk = new JSONObject(zeroMismatch.toString()).put("answers", new JSONArray());
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(zeroOk, "ex__r3", "cid_r3", "sess_r3"));

        // Malformed answer entry & duplicate questionId
        JSONObject malformedAns = new JSONObject(valid.toString())
                .put("answers", new JSONArray().put("not_an_object"));
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(malformedAns, "ex__r3", "cid_r3", "sess_r3"));
        JSONObject dupAns = new JSONObject(valid.toString())
                .put("total", 2).put("unattempted", 2)
                .put("answers", new JSONArray()
                        .put(new JSONObject().put("questionId", "q_dup").put("selected", ""))
                        .put(new JSONObject().put("questionId", "q_dup").put("selected", "")));
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(dupAns, "ex__r3", "cid_r3", "sess_r3"));
    }

    @Test
    public void r2_verifyDraftMembershipInPaperPreventsWrongPaperMerge() throws Exception {
        List<EveExamModels.TestQuestion> paper = new ArrayList<>();
        paper.add(new EveExamModels.TestQuestion(
                "q_real_1", "ex__off", 1, "Q1", "", "A", "B", "C", "D", "", "", "", "", "Math"));
        paper.add(new EveExamModels.TestQuestion(
                "q_real_2", "ex__off", 2, "Q2", "", "A", "B", "C", "D", "", "", "", "", "Math"));

        JSONObject matchingRoot = new JSONObject()
                .put("picks", new JSONObject().put("q_real_1", "B"))
                .put("bookmarks", new JSONArray().put("q_real_2"));
        EveTestPlayerFragment.LoadedDraftInfo matchDraft = new EveTestPlayerFragment.LoadedDraftInfo(
                true, false, "uid_a", "cid_off_1", true, false, matchingRoot, matchingRoot.toString());
        assertTrue(EveTestPlayerFragment.verifyDraftMembershipInPaper(matchDraft, paper));

        JSONObject mismatchedRoot = new JSONObject()
                .put("picks", new JSONObject().put("q_replaced_99", "A"));
        EveTestPlayerFragment.LoadedDraftInfo badDraft = new EveTestPlayerFragment.LoadedDraftInfo(
                true, false, "uid_a", "cid_off_1", true, false, mismatchedRoot, mismatchedRoot.toString());
        assertFalse("draft referencing unknown questionId MUST NOT merge into replaced paper",
                EveTestPlayerFragment.verifyDraftMembershipInPaper(badDraft, paper));
    }

    @Test
    public void r3_legacyV1CasMigrationOwnerScopedEraseAndCheckedRead() throws Exception {
        EveExamModels.PendingSubmitRecord v1Alice = makePending(
                "uid_alice", "ex__v1", "cid_v1", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
        EveExamModels.PendingSubmitRecord v3Bob = makePending(
                "uid_bob", "ex__v1", "cid_bob", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
        assertTrue(storage.savePendingSubmit("ex__v1", v1Alice.toEnvelopeJson().toString()));
        assertTrue(storage.savePendingSubmitRecordIfAbsent(v3Bob));

        // Legacy proven-owner v1 record MUST CAS-transition and atomically promote to v3
        EveExamModels.PendingSubmitRecord nextAlice = v1Alice.withState(
                EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, 1, 5000L, 503, "retry", 200L);
        assertTrue(storage.updatePendingSubmitRecordIfMatching(v1Alice, nextAlice));
        assertEquals("", storage.loadPendingSubmit("ex__v1"));
        EveExamModels.PendingSubmitRecord promoted = storage.loadPendingSubmitRecord("uid_alice", "ex__v1", "cid_v1");
        assertNotNull(promoted);
        assertEquals(EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, promoted.state);

        // Owner-scoped erase deletes ONLY Alice's record, preserving Bob's and unbound legacy v1
        assertTrue(storage.savePendingSubmit("ex__unbound", "{\"examId\":\"ex__unbound\",\"answers\":[]}"));
        assertEquals(1, storage.clearPendingSubmitsForOwner("uid_alice"));
        assertNull(storage.loadPendingSubmitRecord("uid_alice", "ex__v1", "cid_v1"));
        assertNotNull(storage.loadPendingSubmitRecord("uid_bob", "ex__v1", "cid_bob"));
        assertTrue(storage.listLegacyUnboundPendingSubmits().containsKey("ex__unbound"));

        // Checked read distinguishes empty (ok=true) from closed storage error (ok=false)
        EveStorage.PendingReadResult emptyOk = storage.listPendingSubmitRecordsForOwnerAndAttemptChecked("uid_alice", "ex__v1");
        assertTrue(emptyOk.ok);
        assertTrue(emptyOk.records.isEmpty());
        storage.close();
        EveStorage.PendingReadResult closedErr = storage.listPendingSubmitRecordsForOwnerAndAttemptChecked("uid_bob", "ex__v1");
        assertFalse(closedErr.ok);
    }

    @Test
    public void r3_authManagerAccountSwitchBumpsGenerationAndValidatesProfileOwner() {
        org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        long genBefore = auth.getAccountGeneration(0);
        auth.onActiveTelegramAccountChanged(0);
        assertTrue("account change MUST bump generation", auth.getAccountGeneration(0) > genBefore);

        long currentGen = auth.getAccountGeneration(0);
        String scope = org.telegram.ui.eve.auth.EveAuthManager.resolveAccountScopeKey(0);
        org.telegram.ui.eve.auth.EveUserProfile wrongOwner = new org.telegram.ui.eve.auth.EveUserProfile(
                "uid_other", "eve_1", "Other", "", "", "telegram_student", true,
                org.telegram.ui.eve.auth.EveUserProfile.STATUS_ACTIVE,
                false, "", "General", "", 1L, 1L, 1L, true);
        assertFalse("profile with mismatched expectedOwnerUid must be rejected",
                auth.saveCachedProfileForIdentity(0, scope, currentGen, "uid_expected", wrongOwner));
    }

    @Test
    public void w15_checkedOwnerClearAndNonDestructiveSignOutPreserveUnrelatedAndLegacyRows() throws Exception {
        // Seed Alice (v3, owner-bound v2, owner-bound v1), Bob (v3), unbound v1, and malformed v1
        EveExamModels.PendingSubmitRecord aliceV3 = makePending(
                "uid_alice", "ex__a3", "cid_a3", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
        EveExamModels.PendingSubmitRecord aliceV2 = makePending(
                "uid_alice", "ex__a2", "cid_a2", EveExamModels.PendingSubmitState.RETRYABLE_FAILURE, 1, 100L);
        EveExamModels.PendingSubmitRecord aliceV1 = makePending(
                "uid_alice", "ex__a1", "cid_a1", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
        EveExamModels.PendingSubmitRecord bobV3 = makePending(
                "uid_bob", "ex__b3", "cid_b3", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);

        assertTrue(storage.savePendingSubmitRecordIfAbsent(aliceV3));
        storage.saveKvCache(EveStorage.buildOwnerPendingKey("uid_alice", "ex__a2"), aliceV2.toEnvelopeJson().toString(), false);
        assertTrue(storage.savePendingSubmit("ex__a1", aliceV1.toEnvelopeJson().toString()));
        assertTrue(storage.savePendingSubmitRecordIfAbsent(bobV3));
        assertTrue(storage.savePendingSubmit("ex__unbound", "{\"examId\":\"ex__unbound\",\"answers\":[]}"));
        assertTrue(storage.savePendingSubmit("ex__malformed", "{not-json"));

        // Non-destructive default clearCacheOnSignOut() and clearUserData() preserve ALL pending records
        EveBackendClient unusedClient = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("unused");
        });
        EveExamRepository repo = new EveExamRepository(unusedClient, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.clearCacheOnSignOut();
        assertNotNull(storage.loadPendingSubmitRecord("uid_alice", "ex__a3", "cid_a3"));
        assertNotNull(storage.loadPendingSubmitRecord("uid_bob", "ex__b3", "cid_b3"));
        assertTrue(storage.listLegacyUnboundPendingSubmits().containsKey("ex__unbound"));

        // Seed owner-scoped drafts for Alice and Bob
        SharedPreferences drafts = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        drafts.edit()
                .putString(EveExamRepository.buildDraftPrefsKey("uid_alice", "ex__a3"), "{\"picks\":{}}")
                .putString(EveExamRepository.buildDraftPrefsKey("uid_bob", "ex__b3"), "{\"picks\":{}}")
                .commit();

        // Zero matching rows returns ok=true, deletedCount=0 (distinct from storage error)
        EveStorage.PendingClearResult zeroOk = storage.clearPendingSubmitsForOwnerChecked("uid_nobody");
        assertTrue(zeroOk.ok);
        assertEquals(0, zeroOk.deletedCount);
        assertNull(zeroOk.error);

        // Blank ownerUid fails closed with ok=false
        EveStorage.PendingClearResult blankErr = storage.clearPendingSubmitsForOwnerChecked("   ");
        assertFalse(blankErr.ok);
        assertNotNull(blankErr.error);

        // Account switch during deletion (clearActiveSessionCaches=false) erases ONLY Alice's pending + drafts
        EveStorage.PendingClearResult aliceDel = repo.clearDeletedOwnerExamData("uid_alice", false);
        assertTrue(aliceDel.ok);
        assertEquals(3, aliceDel.deletedCount);
        assertNull(storage.loadPendingSubmitRecord("uid_alice", "ex__a3", "cid_a3"));
        assertEquals("", storage.loadKvCache(EveStorage.buildOwnerPendingKey("uid_alice", "ex__a2")));
        assertEquals("", storage.loadPendingSubmit("ex__a1"));
        assertNotNull("Bob pending must remain intact", storage.loadPendingSubmitRecord("uid_bob", "ex__b3", "cid_b3"));
        assertTrue("Unbound legacy v1 must stay quarantined", storage.listLegacyUnboundPendingSubmits().containsKey("ex__unbound"));
        assertTrue("Malformed legacy v1 must stay quarantined", storage.listLegacyUnboundPendingSubmits().containsKey("ex__malformed"));
        assertFalse(drafts.contains(EveExamRepository.buildDraftPrefsKey("uid_alice", "ex__a3")));
        assertTrue("Bob draft must remain intact", drafts.contains(EveExamRepository.buildDraftPrefsKey("uid_bob", "ex__b3")));

        // Closed/unavailable storage returns ok=false (never disguised as zero-row success)
        storage.close();
        EveStorage.PendingClearResult closedErr = storage.clearPendingSubmitsForOwnerChecked("uid_bob");
        assertFalse(closedErr.ok);
        assertNotNull(closedErr.error);
    }

    @Test
    public void w15_deleteCleanupMarkerSurvivesFailedLocalCleanupAndRecoversWithoutReauth() throws Exception {
        org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        String scope = org.telegram.ui.eve.auth.EveAuthManager.resolveAccountScopeKey(0);
        long staleGen = auth.getAccountGeneration(0);

        // Simulate A -> B -> A switch bumping generation before delayed cleanup runs
        auth.onActiveTelegramAccountChanged(1);
        auth.onActiveTelegramAccountChanged(0);
        assertTrue("A->B->A MUST have strictly newer generation", auth.getAccountGeneration(0) > staleGen);

        // Complete cleanup with stale generation against closed test storage leaves pending marker
        EveExamRepository repo = EveExamRepository.getInstance();
        storage.close();
        repo.clearDeletedOwnerExamData("uid_del_rec", false);
        assertFalse(storage.clearPendingSubmitsForOwnerChecked("uid_del_rec").ok);

        // Verify pending cleanup marker helper handles valid owner cleanly
        String markerKey = "pending_delete_cleanup_v1_" + EveStorage.buildOwnerScopeToken("uid_del_rec");
        appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE)
                .edit()
                .putString(markerKey, "uid_del_rec")
                .commit();
        assertTrue(auth.hasPendingDeletedOwnerCleanup("uid_del_rec"));

        // Retry completes cleanup without re-authentication and removes marker
        assertTrue(auth.retryPendingDeletedOwnerCleanups());
        assertFalse(auth.hasPendingDeletedOwnerCleanup("uid_del_rec"));
    }

    private static EveExamModels.PendingSubmitRecord makePending(
            String owner, String key, String cid, EveExamModels.PendingSubmitState state, int retries, long updatedAt) {
        return new EveExamModels.PendingSubmitRecord(
                owner, key, cid, state, retries, 0L, 0, "", updatedAt, updatedAt,
                "{\"examId\":\"" + key + "\",\"expectedUid\":\"" + owner + "\",\"clientAttemptId\":\"" + cid + "\",\"answers\":[]}");
    }

    private static EveExamModels.AttemptResult makeResult(String id, String examId) {
        return new EveExamModels.AttemptResult(
                id, examId, "Exam", "General", "Student",
                1.0, 1, 1, 0, 0, 1000L, 10, 1,
                java.util.Collections.emptyList());
    }
}
