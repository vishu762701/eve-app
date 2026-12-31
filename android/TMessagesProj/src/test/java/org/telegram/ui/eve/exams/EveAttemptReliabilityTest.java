package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;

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
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.admin.EveAdminExamEditorHelper;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }

                @Override
                protected ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new ILocationServiceProvider() {
                        @Override public void init(Context ctx) {}
                        @Override public ILocationRequest onCreateLocationRequest() {
                            return new ILocationRequest() {
                                @Override public void setPriority(int priority) {}
                                @Override public void setInterval(long interval) {}
                                @Override public void setFastestInterval(long interval) {}
                            };
                        }
                        @Override public IMapApiClient onCreateLocationServicesAPI(
                                Context ctx,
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
        setTelegramSlotUser(0, 12345L, "Alice");
        UserConfig.selectedAccount = 0;
        String scope = "tg_12345";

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
        auth.evictMemoryTokenCacheForTest(scope);
        UserConfig.getInstance(0).clearConfig();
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
        EveStorage.PendingClearResult aliceDel = repo.clearDeletedOwnerExamData(0, "uid_alice", false);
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
        EveBackendClient unusedClient = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("unused");
        });
        EveExamRepository repo = new EveExamRepository(unusedClient, null, false, cb -> cb.onComplete("tok", ""), storage);
        storage.close();
        assertFalse(repo.clearDeletedOwnerExamData(0, "uid_del_rec", false).ok);
        assertFalse(storage.clearPendingSubmitsForOwnerChecked("uid_del_rec").ok);

        // Legacy UID-only marker whose originating slot cannot be proven MUST stay quarantined
        // rather than adopting mutable UserConfig.selectedAccount.
        String markerKey = "pending_delete_cleanup_v1_" + EveStorage.buildOwnerScopeToken("uid_del_rec");
        appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE)
                .edit()
                .putString(markerKey, "uid_del_rec")
                .commit();
        assertTrue(auth.hasPendingDeletedOwnerCleanup("uid_del_rec"));

        assertFalse("Unresolvable legacy UID-only marker must not guess selectedAccount",
                auth.retryPendingDeletedOwnerCleanups());
        assertTrue("Unresolvable legacy UID-only marker must remain durable",
                auth.hasPendingDeletedOwnerCleanup("uid_del_rec"));
        appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE)
                .edit()
                .remove(markerKey)
                .commit();
    }

    @Test
    public void w15_final_crossAccountSwitchRestartSlotReuseAndIdempotency() throws Exception {
        final File dbFileA = File.createTempFile("eve_w15f_slot0_", ".db");
        final File dbFileB = File.createTempFile("eve_w15f_slot1_", ".db");
        dbFileA.delete();
        dbFileB.delete();
        final EveStorage storageA = EveStorage.createIsolatedForTest(0, dbFileA);
        final EveStorage storageB = EveStorage.createIsolatedForTest(1, dbFileB);
        final org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        final SharedPreferences authPrefs = appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE);
        final SharedPreferences drafts = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        final ExecutorService syncExec = directExecutorService();

        final String uidA = "tg:1001";
        final String scopeA = "tg_1001";
        final String uidB = "tg:2002";
        final String scopeB = "tg_2002";
        final String uidC = "tg:3003";
        final String scopeC = "tg_3003";
        final String entKeyA = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken(scopeA + "|" + uidA);
        final String entKeyB = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken(scopeB + "|" + uidB);
        final String entKeyC = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken(scopeC + "|" + uidC);
        final String publicPlanKey = "eve_premium_public_plan_v2";

        try {
            authPrefs.edit().clear().commit();
            drafts.edit().clear().commit();

            // Set up distinct real Telegram accounts in slot 0 (A) and slot 1 (B)
            setTelegramSlotUser(0, 1001L, "Alice");
            setTelegramSlotUser(1, 2002L, "Bob");
            UserConfig.selectedAccount = 0;

            EveBackendClient unusedClient = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
                throw new IOException("unused");
            });
            EveExamRepository multiRepo = new EveExamRepository(unusedClient, null, false, cb -> cb.onComplete("tok", ""), storageA);
            multiRepo.setAccountStorageProviderForTest(acct -> acct == 0 ? storageA : (acct == 1 ? storageB : null));
            EveExamRepository.setInstanceForTest(multiRepo);

            final AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> identityRef =
                    new AtomicReference<>(new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, scopeA, uidA, 1L, false));
            org.telegram.ui.eve.premium.EvePremiumRepository premRepo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                    new org.telegram.ui.eve.premium.EvePremiumRepository.IdentitySource() {
                        @Override
                        public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureCurrent() {
                            return identityRef.get();
                        }

                        @Override
                        public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureForAccount(int account) {
                            return identityRef.get();
                        }
                    },
                    realKvStoragePort(storageA, storageB, new AtomicBoolean(false), null, null),
                    new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
                        @Override
                        public JSONObject getJsonRoot(String path, String token) throws Exception {
                            throw new IOException("unused");
                        }

                        @Override
                        public JSONObject postJsonRoot(String path, String token, JSONObject body) throws Exception {
                            throw new IOException("unused");
                        }
                    },
                    (account, forceRefresh, callback) -> callback.onToken("", "no-auth"),
                    syncExec,
                    () -> 1_800_000_000_000L,
                    Runnable::run);
            org.telegram.ui.eve.premium.EvePremiumRepository.setInstanceForTest(premRepo);

            // Seed real pending records with the SAME attemptKey in A's slot-0 DB and B's slot-1 DB
            EveExamModels.PendingSubmitRecord recA = makePending(
                    uidA, "ex__shared", "cid_a", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
            EveExamModels.PendingSubmitRecord recB = makePending(
                    uidB, "ex__shared", "cid_b", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageB.savePendingSubmitRecordIfAbsent(recB));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            assertTrue(storageA.saveKvCacheChecked(publicPlanKey, "{\"isEnabled\":true}", false));
            assertTrue(storageB.saveKvCacheChecked(entKeyB, "{\"schema\":2}", true));
            drafts.edit()
                    .putString(EveExamRepository.buildDraftPrefsKey(uidA, "ex__shared"), "{\"picks\":{}}")
                    .putString(EveExamRepository.buildDraftPrefsKey(uidB, "ex__shared"), "{\"picks\":{}}")
                    .commit();
            authPrefs.edit()
                    .putString("student_jwt_v2_" + scopeA, "jwt_a")
                    .putLong("student_jwt_exp_v2_" + scopeA, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeA, uidA)
                    .putString("account_profile_json_" + scopeA, "{\"uid\":\"" + uidA + "\"}")
                    .putString("student_jwt_v2_" + scopeB, "jwt_b")
                    .putLong("student_jwt_exp_v2_" + scopeB, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeB, uidB)
                    .putString("account_profile_json_" + scopeB, "{\"uid\":\"" + uidB + "\"}")
                    .putString("cached_profile_json", "{\"uid\":\"" + uidB + "\"}")
                    .commit();

            long genA = auth.getAccountGeneration(0);
            // Switch selected account to B (slot 1) BEFORE A's confirmed deletion cleanup runs.
            // Re-seed B's active user-scoped private premium cache post-switch (since onAccountChanged
            // intentionally clears prior user_scoped KV entries while preserving pending submits).
            UserConfig.selectedAccount = 1;
            auth.onActiveTelegramAccountChanged(1);
            assertTrue(storageB.saveKvCacheChecked(entKeyB, "{\"schema\":2}", true));
            identityRef.set(new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(1, scopeB, uidB, 2L, false));

            // Scenarios 1, 2, 4: A cleanup while B selected with stale A generation (no bump to current slot)
            assertTrue(auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "1001", uidA, genA));
            assertNull("A pending in slot 0 must be deleted", storageA.loadPendingSubmitRecord(uidA, "ex__shared", "cid_a"));
            assertNotNull("B pending in slot 1 must stay intact", storageB.loadPendingSubmitRecord(uidB, "ex__shared", "cid_b"));
            assertEquals("A private premium cache must be deleted", "", storageA.loadKvCache(entKeyA));
            assertFalse("Public plan cache must stay intact", storageA.loadKvCache(publicPlanKey).isEmpty());
            assertFalse("B private premium cache must stay intact", storageB.loadKvCache(entKeyB).isEmpty());
            assertFalse(drafts.contains(EveExamRepository.buildDraftPrefsKey(uidA, "ex__shared")));
            assertTrue(drafts.contains(EveExamRepository.buildDraftPrefsKey(uidB, "ex__shared")));
            assertFalse(authPrefs.contains("student_jwt_v2_" + scopeA));
            assertTrue(authPrefs.contains("student_jwt_v2_" + scopeB));
            assertTrue("B cached_profile_json must stay intact", authPrefs.contains("cached_profile_json"));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));

            // Scenario 14: Repeated cleanup is idempotent
            assertTrue(auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "1001", uidA, genA));
            assertNotNull(storageB.loadPendingSubmitRecord(uidB, "ex__shared", "cid_b"));

            // Scenario 3 & 10: Restart recovery with B selected and A v2 marker outstanding (without A auth!)
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            String markerKeyA = "pending_delete_cleanup_v1_" + EveStorage.buildOwnerScopeToken(uidA);
            JSONObject v2Marker = new JSONObject()
                    .put("v", 2)
                    .put("uid", uidA)
                    .put("account", 0)
                    .put("scope", scopeA)
                    .put("tgUserId", "1001")
                    .put("examDone", false)
                    .put("premiumDone", false)
                    .put("sessionDone", false);
            authPrefs.edit().putString(markerKeyA, v2Marker.toString()).commit();
            UserConfig.selectedAccount = 1;
            assertTrue("Startup retry with B selected must finish A cleanup without re-auth",
                    auth.retryPendingDeletedOwnerCleanups());
            assertNull(storageA.loadPendingSubmitRecord(uidA, "ex__shared", "cid_a"));
            assertEquals("", storageA.loadKvCache(entKeyA));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));
            assertNotNull("B pending must survive A startup recovery", storageB.loadPendingSubmitRecord(uidB, "ex__shared", "cid_b"));

            // Scenario 5: Telegram slot 0 reused by owner C while delayed A cleanup runs
            setTelegramSlotUser(0, 3003L, "Charlie");
            EveExamModels.PendingSubmitRecord recC = makePending(
                    uidC, "ex__shared", "cid_c", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 200L);
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recC));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            assertTrue(storageA.saveKvCacheChecked(entKeyC, "{\"schema\":2}", true));
            drafts.edit()
                    .putString(EveExamRepository.buildDraftPrefsKey(uidA, "ex__shared"), "{\"picks\":{}}")
                    .putString(EveExamRepository.buildDraftPrefsKey(uidC, "ex__shared"), "{\"picks\":{}}")
                    .commit();
            authPrefs.edit()
                    .putString("student_jwt_v2_" + scopeC, "jwt_c")
                    .putLong("student_jwt_exp_v2_" + scopeC, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeC, uidC)
                    .commit();
            long genC = auth.getAccountGeneration(0);
            assertTrue(auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "1001", uidA, genA));
            assertNull(storageA.loadPendingSubmitRecord(uidA, "ex__shared", "cid_a"));
            assertNotNull("New slot owner C pending must survive A cleanup",
                    storageA.loadPendingSubmitRecord(uidC, "ex__shared", "cid_c"));
            assertFalse("New slot owner C premium cache must survive A cleanup",
                    storageA.loadKvCache(entKeyC).isEmpty());
            assertTrue(drafts.contains(EveExamRepository.buildDraftPrefsKey(uidC, "ex__shared")));
            assertTrue(authPrefs.contains("student_jwt_v2_" + scopeC));
            assertEquals("Slot reuse cleanup must not bump C's generation", genC, auth.getAccountGeneration(0));

            // Scenario 13b: Unambiguous legacy UID-only marker bound to slot 0 resolves to slot 0 while slot 1 is selected
            setTelegramSlotUser(0, 1001L, "Alice");
            UserConfig.selectedAccount = 1;
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            authPrefs.edit().putString(markerKeyA, uidA).commit();
            assertTrue(auth.retryPendingDeletedOwnerCleanups());
            assertNull(storageA.loadPendingSubmitRecord(uidA, "ex__shared", "cid_a"));
            assertNotNull(storageB.loadPendingSubmitRecord(uidB, "ex__shared", "cid_b"));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));

            // Scenario 13c: Ambiguous legacy UID-only marker matching two slots refuses to guess
            setTelegramSlotUser(1, 1001L, "AliceDup");
            authPrefs.edit().putString(markerKeyA, uidA).commit();
            assertFalse("Ambiguous legacy marker matching two slots must stay quarantined",
                    auth.retryPendingDeletedOwnerCleanups());
            assertTrue(auth.hasPendingDeletedOwnerCleanup(uidA));
        } finally {
            ApplicationLoader.applicationContext = appContext;
            EveExamRepository.setInstanceForTest(null);
            org.telegram.ui.eve.premium.EvePremiumRepository.setInstanceForTest(null);
            UserConfig.getInstance(0).clearConfig();
            UserConfig.getInstance(1).clearConfig();
            UserConfig.selectedAccount = 0;
            authPrefs.edit().clear().commit();
            drafts.edit().clear().commit();
            syncExec.shutdownNow();
            storageA.close();
            storageB.close();
            dbFileA.delete();
            dbFileB.delete();
        }
    }

    @Test
    public void w15_final_partialFailuresMarkerCommitFailuresDelayedWriteAndRemoteFailure() throws Exception {
        final File dbFileA = File.createTempFile("eve_w15f_fail0_", ".db");
        final File dbFileB = File.createTempFile("eve_w15f_fail1_", ".db");
        dbFileA.delete();
        dbFileB.delete();
        final EveStorage storageA = EveStorage.createIsolatedForTest(0, dbFileA);
        final EveStorage storageB = EveStorage.createIsolatedForTest(1, dbFileB);
        final org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        final SharedPreferences realAuthPrefs = appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE);
        final SharedPreferences drafts = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        final ExecutorService syncExec = directExecutorService();

        final AtomicBoolean failMarkerPut = new AtomicBoolean(false);
        final AtomicBoolean failMarkerRemove = new AtomicBoolean(false);
        final AtomicBoolean failPremiumDelete = new AtomicBoolean(false);
        final AtomicBoolean deferPremiumQueue = new AtomicBoolean(false);
        final List<Runnable> deferredPremiumTasks = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Thread> lastPremiumDeleteThread = new AtomicReference<>();
        final AtomicReference<Thread> lastExamResolveThread = new AtomicReference<>();

        final String uidA = "tg:4001";
        final String scopeA = "tg_4001";
        final String entKeyA = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken(scopeA + "|" + uidA);
        final String publicPlanKey = "eve_premium_public_plan_v2";
        final String markerKeyA = "pending_delete_cleanup_v1_" + EveStorage.buildOwnerScopeToken(uidA);

        try {
            realAuthPrefs.edit().clear().commit();
            drafts.edit().clear().commit();
            ApplicationLoader.applicationContext = new ControllableAuthPrefsContext(
                    appContext, "eve_auth_session", failMarkerPut, failMarkerRemove);

            setTelegramSlotUser(0, 4001L, "AliceFail");
            UserConfig.selectedAccount = 0;

            final AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> identityRef =
                    new AtomicReference<>(new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, scopeA, uidA, 1L, false));
            org.telegram.ui.eve.premium.EvePremiumRepository premRepo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                    new org.telegram.ui.eve.premium.EvePremiumRepository.IdentitySource() {
                        @Override
                        public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureCurrent() {
                            return identityRef.get();
                        }

                        @Override
                        public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureForAccount(int account) {
                            return identityRef.get();
                        }
                    },
                    realKvStoragePort(storageA, storageB, failPremiumDelete, deferPremiumQueue, deferredPremiumTasks, lastPremiumDeleteThread),
                    new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
                        @Override
                        public JSONObject getJsonRoot(String path, String token) throws Exception {
                            if (path.contains("/api/premium/plan")) {
                                return new JSONObject("{\"success\":true,\"data\":{\"isEnabled\":true,\"planId\":\"p1\",\"planName\":\"Pro\",\"priceInr\":99}}");
                            }
                            return new JSONObject("{\"success\":true,\"data\":{\"isPremium\":true,\"status\":\"ACTIVE\",\"planName\":\"Pro\",\"activatedAt\":1700000000000,\"expiresAt\":1900000000000,\"isLifetime\":false,\"source\":\"PLAY\"}}");
                        }

                        @Override
                        public JSONObject postJsonRoot(String path, String token, JSONObject body) throws Exception {
                            throw new IOException("unused");
                        }
                    },
                    (account, forceRefresh, callback) -> callback.onToken("tok_a", null),
                    syncExec,
                    () -> 1_800_000_000_000L,
                    Runnable::run);
            org.telegram.ui.eve.premium.EvePremiumRepository.setInstanceForTest(premRepo);

            final AtomicBoolean examUnavailable = new AtomicBoolean(false);
            EveBackendClient unusedClient = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
                throw new IOException("unused");
            });
            EveExamRepository multiRepo = new EveExamRepository(unusedClient, null, false, cb -> cb.onComplete("tok", ""), storageA);
            multiRepo.setAccountStorageProviderForTest(acct -> {
                lastExamResolveThread.set(Thread.currentThread());
                if (acct == 0) {
                    return examUnavailable.get() ? null : storageA;
                }
                return acct == 1 ? storageB : null;
            });
            EveExamRepository.setInstanceForTest(multiRepo);

            EveExamModels.PendingSubmitRecord recA = makePending(
                    uidA, "ex__fail", "cid_f1", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);

            // Scenario 6: Marker persistence failure -> MUST NOT claim complete cleanup
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            failMarkerPut.set(true);
            assertFalse("Failed marker commit must never report complete cleanup",
                    auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "4001", uidA, auth.getAccountGeneration(0)));
            failMarkerPut.set(false);

            // Scenario 7: Marker removal failure -> returns false & keeps durable marker until next retry
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            failMarkerRemove.set(true);
            assertFalse("Failed marker removal must return false",
                    auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "4001", uidA, auth.getAccountGeneration(0)));
            assertTrue("Marker must stay persisted when removal failed", auth.hasPendingDeletedOwnerCleanup(uidA));
            failMarkerRemove.set(false);
            assertTrue("Subsequent retry removes completed marker cleanly", auth.retryPendingDeletedOwnerCleanups());
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));

            // Scenario 8: Exam succeeds, premium fails -> persists examDone=true, premiumDone=false; retry finishes premium
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            failPremiumDelete.set(true);
            assertFalse(auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "4001", uidA, auth.getAccountGeneration(0)));
            assertNull("Exam step completed even though premium failed",
                    storageA.loadPendingSubmitRecord(uidA, "ex__fail", "cid_f1"));
            assertTrue(auth.hasPendingDeletedOwnerCleanup(uidA));
            JSONObject afterPremFail = new JSONObject(realAuthPrefs.getString(markerKeyA, "{}"));
            assertTrue(afterPremFail.optBoolean("examDone", false));
            assertFalse(afterPremFail.optBoolean("premiumDone", true));
            failPremiumDelete.set(false);
            assertTrue(auth.retryPendingDeletedOwnerCleanups());
            assertEquals("", storageA.loadKvCache(entKeyA));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));

            // Scenario 9: Premium succeeds, exam fails -> persists premiumDone=true, examDone=false; retry finishes exam
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            examUnavailable.set(true);
            assertFalse(auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "4001", uidA, auth.getAccountGeneration(0)));
            assertEquals("", storageA.loadKvCache(entKeyA));
            assertNotNull("Exam pending remains intact when exam storage unavailable",
                    storageA.loadPendingSubmitRecord(uidA, "ex__fail", "cid_f1"));
            assertTrue(auth.hasPendingDeletedOwnerCleanup(uidA));
            JSONObject afterExamFail = new JSONObject(realAuthPrefs.getString(markerKeyA, "{}"));
            assertTrue(afterExamFail.optBoolean("premiumDone", false));
            assertFalse(afterExamFail.optBoolean("examDone", true));
            examUnavailable.set(false);
            assertTrue(auth.retryPendingDeletedOwnerCleanups());
            assertNull(storageA.loadPendingSubmitRecord(uidA, "ex__fail", "cid_f1"));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));

            // Scenario 11: Delayed private premium write cannot resurrect erased owner cache; public plan stays intact
            deferPremiumQueue.set(true);
            CountDownLatch snapLatch = new CountDownLatch(1);
            premRepo.loadSnapshot(identityRef.get(), (snap, err) -> snapLatch.countDown());
            assertTrue(snapLatch.await(3, TimeUnit.SECONDS));
            assertFalse("Delayed premium persistence tasks should be queued", deferredPremiumTasks.isEmpty());
            assertTrue(premRepo.clearForDeletedOwnerChecked(0, scopeA, uidA));
            deferPremiumQueue.set(false);
            synchronized (deferredPremiumTasks) {
                for (Runnable r : deferredPremiumTasks) {
                    r.run();
                }
                deferredPremiumTasks.clear();
            }
            assertEquals("Delayed write after deletion must not resurrect private entitlement cache",
                    "", storageA.loadKvCache(entKeyA));
            assertTrue(storageA.saveKvCacheChecked(publicPlanKey, "{\"isEnabled\":true}", false));
            assertTrue(premRepo.clearForDeletedOwnerChecked(0, scopeA, uidA));
            assertFalse("Public plan cache must remain intact after deleted owner premium clear",
                    storageA.loadKvCache(publicPlanKey).isEmpty());

            // Scenario 12: Failed/uncertain remote deletion preserves ALL local data and creates NO marker
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            drafts.edit().putString(EveExamRepository.buildDraftPrefsKey(uidA, "ex__fail"), "{\"picks\":{}}").commit();
            realAuthPrefs.edit()
                    .putString("student_jwt_v2_" + scopeA, "jwt_a")
                    .putLong("student_jwt_exp_v2_" + scopeA, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeA, uidA)
                    .commit();
            auth.setTelegramProofProviderForTest((acct, tgId) -> "init_data_mock_" + tgId);
            final AtomicBoolean failRemoteDelete = new AtomicBoolean(true);
            auth.setBackendClientForTest(new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
                if (u.endsWith("/api/auth/telegram-student-session")) {
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"token\":\"hdr.4001.sig\",\"uid\":\"" + uidA
                                    + "\",\"telegramUserId\":\"4001\",\"displayName\":\"AliceFail\",\"expiresAt\":"
                                    + (System.currentTimeMillis() + 3600_000L) + ",\"expiresInSeconds\":3600}}");
                }
                if ("DELETE".equals(m) && u.endsWith("/api/users/account")) {
                    if (failRemoteDelete.get()) {
                        throw new IOException("simulated timeout");
                    }
                    return new EveBackendClient.HttpResponse(200, "{\"success\":true}");
                }
                throw new IOException("unexpected " + m + " " + u);
            }));

            AtomicReference<String> deleteErr = new AtomicReference<>();
            CountDownLatch failDelLatch = new CountDownLatch(1);
            auth.deleteEveAccount(null, new org.telegram.ui.eve.auth.EveAuthManager.SimpleCallback() {
                @Override
                public void onSuccess(String message) {
                    failDelLatch.countDown();
                }

                @Override
                public void onError(String message) {
                    deleteErr.set(message);
                    failDelLatch.countDown();
                }
            });
            awaitMainLooperLatch(failDelLatch);
            assertNotNull("Remote failure must invoke onError", deleteErr.get());
            assertNotNull("Remote failure must preserve pending record",
                    storageA.loadPendingSubmitRecord(uidA, "ex__fail", "cid_f1"));
            assertFalse("Remote failure must preserve private premium cache",
                    storageA.loadKvCache(entKeyA).isEmpty());
            assertTrue("Remote failure must preserve draft",
                    drafts.contains(EveExamRepository.buildDraftPrefsKey(uidA, "ex__fail")));
            assertEquals("Uncertain timeout must keep PREPARED marker without confirming",
                    "PREPARED", auth.getPendingDeleteCleanupState(uidA));
            assertFalse("Retry must never erase local data for PREPARED marker",
                    auth.retryPendingDeletedOwnerCleanups());
            assertNotNull("Pending record must survive retry of PREPARED marker",
                    storageA.loadPendingSubmitRecord(uidA, "ex__fail", "cid_f1"));
            assertFalse("Private premium cache must survive retry of PREPARED marker",
                    storageA.loadKvCache(entKeyA).isEmpty());

            // Scenario 15: Confirmed remote deletion runs DB/disk cleanup strictly off the main thread
            lastPremiumDeleteThread.set(null);
            lastExamResolveThread.set(null);
            failRemoteDelete.set(false);
            AtomicReference<String> deleteOk = new AtomicReference<>();
            CountDownLatch okDelLatch = new CountDownLatch(1);
            auth.deleteEveAccount(null, new org.telegram.ui.eve.auth.EveAuthManager.SimpleCallback() {
                @Override
                public void onSuccess(String message) {
                    deleteOk.set(message);
                    okDelLatch.countDown();
                }

                @Override
                public void onError(String message) {
                    okDelLatch.countDown();
                }
            });
            awaitMainLooperLatch(okDelLatch);
            assertEquals("EVE account deleted.", deleteOk.get());
            assertNotNull(lastPremiumDeleteThread.get());
            assertNotEquals("Premium DB cleanup must not run on main thread",
                    Looper.getMainLooper().getThread(), lastPremiumDeleteThread.get());
            assertNotNull(lastExamResolveThread.get());
            assertNotEquals("Exam DB cleanup must not run on main thread",
                    Looper.getMainLooper().getThread(), lastExamResolveThread.get());
            assertNull(storageA.loadPendingSubmitRecord(uidA, "ex__fail", "cid_f1"));
            assertEquals("", storageA.loadKvCache(entKeyA));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));
        } finally {
            ApplicationLoader.applicationContext = appContext;
            EveExamRepository.setInstanceForTest(null);
            org.telegram.ui.eve.premium.EvePremiumRepository.setInstanceForTest(null);
            auth.setTelegramProofProviderForTest(null);
            auth.setBackendClientForTest(new EveBackendClient());
            UserConfig.getInstance(0).clearConfig();
            UserConfig.getInstance(1).clearConfig();
            UserConfig.selectedAccount = 0;
            realAuthPrefs.edit().clear().commit();
            drafts.edit().clear().commit();
            syncExec.shutdownNow();
            storageA.close();
            storageB.close();
            dbFileA.delete();
            dbFileB.delete();
        }
    }

    @Test
    public void w15_durability_preparedLifecycleCheckedUserDataAndStaleIdentityProtection() throws Exception {
        final File dbFileA = File.createTempFile("eve_w15d_slot0_", ".db");
        final File dbFileB = File.createTempFile("eve_w15d_slot1_", ".db");
        dbFileA.delete();
        dbFileB.delete();
        final EveStorage storageA = EveStorage.createIsolatedForTest(0, dbFileA);
        final EveStorage storageB = EveStorage.createIsolatedForTest(1, dbFileB);
        final org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        final SharedPreferences realAuthPrefs = appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE);
        final SharedPreferences drafts = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        final ExecutorService syncExec = directExecutorService();

        final AtomicBoolean failMarkerPut = new AtomicBoolean(false);
        final AtomicBoolean failMarkerRemove = new AtomicBoolean(false);
        final AtomicBoolean examUnavailable = new AtomicBoolean(false);
        final AtomicInteger remoteDeleteCalls = new AtomicInteger(0);
        final AtomicInteger remoteDeleteMode = new AtomicInteger(0); // 0=200, 1=403, 2=200+failConfirmMarker+examUnavailable

        final String uidA = "tg:5001";
        final String scopeA = "tg_5001";
        final String uidB = "tg:5002";
        final String scopeB = "tg_5002";
        final String entKeyA = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken(scopeA + "|" + uidA);
        final String entKeyB = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken(scopeB + "|" + uidB);
        final String publicPlanKey = "eve_premium_public_plan_v2";
        final String markerKeyA = "pending_delete_cleanup_v1_" + EveStorage.buildOwnerScopeToken(uidA);

        try {
            realAuthPrefs.edit().clear().commit();
            drafts.edit().clear().commit();
            ApplicationLoader.applicationContext = new ControllableAuthPrefsContext(
                    appContext, "eve_auth_session", failMarkerPut, failMarkerRemove);

            setTelegramSlotUser(0, 5001L, "AliceDur");
            setTelegramSlotUser(1, 5002L, "BobDur");
            UserConfig.selectedAccount = 0;

            EveBackendClient unusedClient = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
                throw new IOException("unused");
            });
            EveExamRepository multiRepo = new EveExamRepository(unusedClient, null, false, cb -> cb.onComplete("tok", ""), storageA);
            multiRepo.setAccountStorageProviderForTest(acct -> {
                if (acct == 0) return examUnavailable.get() ? null : storageA;
                return acct == 1 ? storageB : null;
            });
            EveExamRepository.setInstanceForTest(multiRepo);

            org.telegram.ui.eve.premium.EvePremiumRepository premRepo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                    new org.telegram.ui.eve.premium.EvePremiumRepository.IdentitySource() {
                        @Override
                        public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureCurrent() {
                            return new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, scopeA, uidA, 1L, false);
                        }

                        @Override
                        public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureForAccount(int account) {
                            return captureCurrent();
                        }
                    },
                    realKvStoragePort(storageA, storageB, new AtomicBoolean(false), null, null),
                    new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
                        @Override public JSONObject getJsonRoot(String path, String token) throws Exception { throw new IOException("unused"); }
                        @Override public JSONObject postJsonRoot(String path, String token, JSONObject body) throws Exception { throw new IOException("unused"); }
                    },
                    (account, forceRefresh, callback) -> callback.onToken("", "no-auth"),
                    syncExec,
                    () -> 1_800_000_000_000L,
                    Runnable::run);
            org.telegram.ui.eve.premium.EvePremiumRepository.setInstanceForTest(premRepo);

            EveExamModels.PendingSubmitRecord recA = makePending(
                    uidA, "ex__dur", "cid_da", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
            EveExamModels.PendingSubmitRecord recB = makePending(
                    uidB, "ex__dur", "cid_db", EveExamModels.PendingSubmitState.FINALIZED_PENDING, 0, 100L);
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageB.savePendingSubmitRecordIfAbsent(recB));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            assertTrue(storageA.saveKvCacheChecked(publicPlanKey, "{\"isEnabled\":true}", false));
            drafts.edit()
                    .putString(EveExamRepository.buildDraftPrefsKey(uidA, "ex__dur"), "{\"picks\":{}}")
                    .commit();
            realAuthPrefs.edit()
                    .putString("student_jwt_v2_" + scopeA, "jwt_a")
                    .putLong("student_jwt_exp_v2_" + scopeA, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeA, uidA)
                    .putString("cached_profile_json", "{\"uid\":\"" + uidA + "\"}")
                    .commit();

            auth.setTelegramProofProviderForTest((acct, tgId) -> "init_data_mock_" + tgId);
            auth.setBackendClientForTest(new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
                if (u.endsWith("/api/auth/telegram-student-session")) {
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"token\":\"hdr.5001.sig\",\"uid\":\"" + uidA
                                    + "\",\"telegramUserId\":\"5001\",\"displayName\":\"AliceDur\",\"expiresAt\":"
                                    + (System.currentTimeMillis() + 3600_000L) + ",\"expiresInSeconds\":3600}}");
                }
                if ("DELETE".equals(m) && u.endsWith("/api/users/account")) {
                    remoteDeleteCalls.incrementAndGet();
                    int mode = remoteDeleteMode.get();
                    if (mode == 1) {
                        return new EveBackendClient.HttpResponse(403, "{\"success\":false,\"error\":\"Forbidden\"}");
                    }
                    if (mode == 2) {
                        failMarkerPut.set(true);
                        examUnavailable.set(true);
                    }
                    return new EveBackendClient.HttpResponse(200, "{\"success\":true}");
                }
                throw new IOException("unexpected " + m + " " + u);
            }));

            // 1. First PREPARED marker commit failure prevents irreversible remote deletion completely
            failMarkerPut.set(true);
            remoteDeleteCalls.set(0);
            AtomicReference<String> err1 = new AtomicReference<>();
            CountDownLatch l1 = new CountDownLatch(1);
            auth.deleteEveAccount(null, new org.telegram.ui.eve.auth.EveAuthManager.SimpleCallback() {
                @Override public void onSuccess(String message) { l1.countDown(); }
                @Override public void onError(String message) { err1.set(message); l1.countDown(); }
            });
            awaitMainLooperLatch(l1);
            assertNotNull(err1.get());
            assertEquals("Remote DELETE must NOT fire when PREPARED marker cannot persist", 0, remoteDeleteCalls.get());
            assertNotNull(storageA.loadPendingSubmitRecord(uidA, "ex__dur", "cid_da"));
            assertFalse(storageA.loadKvCache(entKeyA).isEmpty());
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));
            failMarkerPut.set(false);

            // 2. Definitive 403 rejection preserves local data and clears PREPARED marker
            remoteDeleteMode.set(1);
            remoteDeleteCalls.set(0);
            AtomicReference<String> err403 = new AtomicReference<>();
            CountDownLatch l403 = new CountDownLatch(1);
            auth.deleteEveAccount(null, new org.telegram.ui.eve.auth.EveAuthManager.SimpleCallback() {
                @Override public void onSuccess(String message) { l403.countDown(); }
                @Override public void onError(String message) { err403.set(message); l403.countDown(); }
            });
            awaitMainLooperLatch(l403);
            assertNotNull(err403.get());
            assertEquals(1, remoteDeleteCalls.get());
            assertEquals("Definitive 4xx rejection must clear PREPARED marker", "", auth.getPendingDeleteCleanupState(uidA));
            assertNotNull(storageA.loadPendingSubmitRecord(uidA, "ex__dur", "cid_da"));

            // 3. Process death around confirmation: PREPARED keeps data; backward-compat v2 (no state) & CONFIRMED clean up; unknown state quarantined
            JSONObject bogusMarker = new JSONObject()
                    .put("v", 2).put("state", "UNKNOWN_STATE").put("uid", uidA)
                    .put("account", 0).put("scope", scopeA).put("tgUserId", "5001");
            realAuthPrefs.edit().putString(markerKeyA, bogusMarker.toString()).commit();
            assertFalse("Unknown state marker must be quarantined", auth.retryPendingDeletedOwnerCleanups());
            assertNotNull(storageA.loadPendingSubmitRecord(uidA, "ex__dur", "cid_da"));

            JSONObject legacyV2Confirmed = new JSONObject()
                    .put("v", 2).put("uid", uidA).put("account", 0).put("scope", scopeA)
                    .put("tgUserId", "5001").put("examDone", false).put("premiumDone", false).put("sessionDone", false);
            realAuthPrefs.edit().putString(markerKeyA, legacyV2Confirmed.toString()).commit();
            assertTrue("Backward-compatible v2 marker without state must complete cleanup",
                    auth.retryPendingDeletedOwnerCleanups());
            assertNull(storageA.loadPendingSubmitRecord(uidA, "ex__dur", "cid_da"));
            assertNotNull("Slot 1 B pending must stay untouched", storageB.loadPendingSubmitRecord(uidB, "ex__dur", "cid_db"));
            assertFalse(auth.hasPendingDeletedOwnerCleanup(uidA));

            // 4. PREPARED persisted -> remote returns 200 -> CONFIRMED marker commit fails + exam storage unavailable
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            realAuthPrefs.edit()
                    .putString("student_jwt_v2_" + scopeA, "jwt_a")
                    .putLong("student_jwt_exp_v2_" + scopeA, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeA, uidA)
                    .commit();
            remoteDeleteMode.set(2);
            AtomicReference<String> errPartial = new AtomicReference<>();
            CountDownLatch lPartial = new CountDownLatch(1);
            auth.deleteEveAccount(null, new org.telegram.ui.eve.auth.EveAuthManager.SimpleCallback() {
                @Override public void onSuccess(String message) { lPartial.countDown(); }
                @Override public void onError(String message) { errPartial.set(message); lPartial.countDown(); }
            });
            awaitMainLooperLatch(lPartial);
            assertNotNull(errPartial.get());
            assertFalse("Must not promise automatic retry when CONFIRMED marker save failed",
                    errPartial.get().contains("will retry automatically"));
            assertEquals("PREPARED marker must stay unpromoted when CONFIRMED commit failed",
                    "PREPARED", auth.getPendingDeleteCleanupState(uidA));
            assertNotNull("Exam pending remains intact when exam storage unavailable",
                    storageA.loadPendingSubmitRecord(uidA, "ex__dur", "cid_da"));
            failMarkerPut.set(false);
            examUnavailable.set(false);
            realAuthPrefs.edit().remove(markerKeyA).commit();

            // 5. R2: clearUserDataChecked() commit failure and unavailable-DB (BEGIN) failure keep examDone=false & retryable
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            assertTrue(storageA.saveKvCacheChecked("eve_user_pref_test", "val", true));
            storageA.setCommitHooksForTest(null, new RuntimeException("simulated clearUserData commit failure"));
            assertFalse("clearUserDataChecked must return false on commit failure", storageA.clearUserDataChecked());
            assertFalse("User-scoped KV must roll back on commit failure", storageA.loadKvCache("eve_user_pref_test").isEmpty());
            assertFalse("completeConfirmedAccountDeletionLocalCleanup must fail when clearUserDataChecked fails",
                    auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "5001", uidA, auth.getAccountGeneration(0)));
            JSONObject afterUserDataFail = new JSONObject(realAuthPrefs.getString(markerKeyA, "{}"));
            assertFalse("examDone must remain false when clearUserDataChecked failed",
                    afterUserDataFail.optBoolean("examDone", true));
            storageA.setCommitHooksForTest(null, null);
            assertTrue("Retry after commit failure must complete exam cleanup and clear marker",
                    auth.retryPendingDeletedOwnerCleanups());
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked("eve_user_pref_test", "val", true));
            assertTrue(multiRepo.clearDeletedOwnerExamData(0, uidA, true).ok);
            assertEquals("", storageA.loadKvCache("eve_user_pref_test"));
            assertFalse("Public plan cache must remain intact after clearUserDataChecked",
                    storageA.loadKvCache(publicPlanKey).isEmpty());
            File closedDbFile = File.createTempFile("eve_w15d_closed_", ".db");
            closedDbFile.delete();
            EveStorage closedStorage = EveStorage.createIsolatedForTest(0, closedDbFile);
            closedStorage.close();
            assertFalse("clearUserDataChecked must return false on closed/unavailable DB",
                    closedStorage.clearUserDataChecked());
            closedDbFile.delete();

            // 6. R3: Stale A -> B -> A callback onto active slot 0 must NOT wipe newly authenticated A session
            assertTrue(storageA.savePendingSubmitRecordIfAbsent(recA));
            assertTrue(storageA.saveKvCacheChecked(entKeyA, "{\"schema\":2}", true));
            realAuthPrefs.edit()
                    .putString("student_jwt_v2_" + scopeA, "jwt_a_fresh")
                    .putLong("student_jwt_exp_v2_" + scopeA, System.currentTimeMillis() + 60_000L)
                    .putString("student_jwt_uid_v2_" + scopeA, uidA)
                    .putString("cached_profile_json", "{\"uid\":\"" + uidA + "\"}")
                    .commit();
            long staleGen = auth.getAccountGeneration(0);
            UserConfig.selectedAccount = 1;
            auth.onActiveTelegramAccountChanged(1);
            UserConfig.selectedAccount = 0;
            auth.onActiveTelegramAccountChanged(0);
            assertTrue(auth.getAccountGeneration(0) > staleGen);
            assertFalse("Stale A->B->A cleanup must not falsely mark session cleanup complete",
                    auth.completeConfirmedAccountDeletionLocalCleanup(0, scopeA, "5001", uidA, staleGen));
            assertEquals("Freshly active A token on slot 0 must not be wiped by stale A->B->A callback",
                    "jwt_a_fresh", realAuthPrefs.getString("student_jwt_v2_" + scopeA, ""));
            assertTrue("Freshly active cached_profile_json must survive stale A->B->A callback",
                    realAuthPrefs.contains("cached_profile_json"));
            assertTrue(storageB.saveKvCacheChecked(entKeyB, "{\"schema\":2}", true));
            assertNotNull(storageB.loadPendingSubmitRecord(uidB, "ex__dur", "cid_db"));
        } finally {
            storageA.setCommitHooksForTest(null, null);
            ApplicationLoader.applicationContext = appContext;
            EveExamRepository.setInstanceForTest(null);
            org.telegram.ui.eve.premium.EvePremiumRepository.setInstanceForTest(null);
            auth.setTelegramProofProviderForTest(null);
            auth.setBackendClientForTest(new EveBackendClient());
            UserConfig.getInstance(0).clearConfig();
            UserConfig.getInstance(1).clearConfig();
            UserConfig.selectedAccount = 0;
            realAuthPrefs.edit().clear().commit();
            drafts.edit().clear().commit();
            syncExec.shutdownNow();
            storageA.close();
            storageB.close();
            dbFileA.delete();
            dbFileB.delete();
        }
    }

    private static void setTelegramSlotUser(int account, long userId, String firstName) {
        org.telegram.tgnet.TLRPC.TL_user user = new org.telegram.tgnet.TLRPC.TL_user();
        user.id = userId;
        user.first_name = firstName;
        UserConfig.getInstance(account).setCurrentUser(user);
    }

    private static void awaitMainLooperLatch(CountDownLatch latch) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (latch.getCount() > 0 && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10L);
        }
        assertEquals("async callback latch timed out", 0L, latch.getCount());
    }

    private static ExecutorService directExecutorService() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown = false;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }

    private static org.telegram.ui.eve.premium.EvePremiumRepository.StoragePort realKvStoragePort(
            EveStorage storageA,
            EveStorage storageB,
            AtomicBoolean failDeletes,
            AtomicBoolean deferQueue,
            List<Runnable> deferredTasks) {
        return realKvStoragePort(storageA, storageB, failDeletes, deferQueue, deferredTasks, null);
    }

    private static org.telegram.ui.eve.premium.EvePremiumRepository.StoragePort realKvStoragePort(
            EveStorage storageA,
            EveStorage storageB,
            AtomicBoolean failDeletes,
            AtomicBoolean deferQueue,
            List<Runnable> deferredTasks,
            AtomicReference<Thread> lastDeleteThread) {
        return new org.telegram.ui.eve.premium.EvePremiumRepository.StoragePort() {
            private EveStorage pick(int account) {
                if (account == 0) return storageA;
                if (account == 1) return storageB;
                return null;
            }

            @Override
            public void runAsync(int account, Runnable task) {
                if (deferQueue != null && deferQueue.get() && deferredTasks != null) {
                    deferredTasks.add(task);
                } else {
                    task.run();
                }
            }

            @Override
            public String loadKv(int account, String key) {
                EveStorage s = pick(account);
                return s != null ? s.loadKvCache(key) : "";
            }

            @Override
            public boolean saveKvChecked(int account, String key, String value, boolean userScoped) {
                EveStorage s = pick(account);
                return s != null && s.saveKvCacheChecked(key, value, userScoped);
            }

            @Override
            public void deleteKv(int account, String key) {
                deleteKvChecked(account, key);
            }

            @Override
            public boolean deleteKvChecked(int account, String key) {
                if (lastDeleteThread != null) {
                    lastDeleteThread.set(Thread.currentThread());
                }
                if (failDeletes != null && failDeletes.get()) {
                    return false;
                }
                EveStorage s = pick(account);
                return s != null && s.deleteKvCacheChecked(key);
            }
        };
    }

    private static final class ControllableAuthPrefsContext extends ContextWrapper {
        private final String targetName;
        private final AtomicBoolean failMarkerPut;
        private final AtomicBoolean failMarkerRemove;

        ControllableAuthPrefsContext(
                Context base,
                String targetName,
                AtomicBoolean failMarkerPut,
                AtomicBoolean failMarkerRemove) {
            super(base);
            this.targetName = targetName;
            this.failMarkerPut = failMarkerPut;
            this.failMarkerRemove = failMarkerRemove;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            SharedPreferences delegate = super.getSharedPreferences(name, mode);
            if (!targetName.equals(name)) {
                return delegate;
            }
            return new SharedPreferences() {
                @Override
                public Map<String, ?> getAll() {
                    return delegate.getAll();
                }

                @Override
                public String getString(String key, String defValue) {
                    return delegate.getString(key, defValue);
                }

                @Override
                public Set<String> getStringSet(String key, Set<String> defValues) {
                    return delegate.getStringSet(key, defValues);
                }

                @Override
                public int getInt(String key, int defValue) {
                    return delegate.getInt(key, defValue);
                }

                @Override
                public long getLong(String key, long defValue) {
                    return delegate.getLong(key, defValue);
                }

                @Override
                public float getFloat(String key, float defValue) {
                    return delegate.getFloat(key, defValue);
                }

                @Override
                public boolean getBoolean(String key, boolean defValue) {
                    return delegate.getBoolean(key, defValue);
                }

                @Override
                public boolean contains(String key) {
                    return delegate.contains(key);
                }

                @Override
                public Editor edit() {
                    final Editor real = delegate.edit();
                    return new Editor() {
                        private boolean writesMarker = false;
                        private boolean removesMarker = false;

                        @Override
                        public Editor putString(String key, String value) {
                            if (key != null && key.startsWith("pending_delete_cleanup_v1_")) {
                                writesMarker = true;
                            }
                            real.putString(key, value);
                            return this;
                        }

                        @Override
                        public Editor putStringSet(String key, Set<String> values) {
                            real.putStringSet(key, values);
                            return this;
                        }

                        @Override
                        public Editor putInt(String key, int value) {
                            real.putInt(key, value);
                            return this;
                        }

                        @Override
                        public Editor putLong(String key, long value) {
                            real.putLong(key, value);
                            return this;
                        }

                        @Override
                        public Editor putFloat(String key, float value) {
                            real.putFloat(key, value);
                            return this;
                        }

                        @Override
                        public Editor putBoolean(String key, boolean value) {
                            real.putBoolean(key, value);
                            return this;
                        }

                        @Override
                        public Editor remove(String key) {
                            if (key != null && key.startsWith("pending_delete_cleanup_v1_")) {
                                removesMarker = true;
                            }
                            real.remove(key);
                            return this;
                        }

                        @Override
                        public Editor clear() {
                            real.clear();
                            return this;
                        }

                        @Override
                        public boolean commit() {
                            if (writesMarker && failMarkerPut.get()) {
                                return false;
                            }
                            if (removesMarker && failMarkerRemove.get()) {
                                return false;
                            }
                            return real.commit();
                        }

                        @Override
                        public void apply() {
                            real.apply();
                        }
                    };
                }

                @Override
                public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
                    delegate.registerOnSharedPreferenceChangeListener(listener);
                }

                @Override
                public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
                    delegate.unregisterOnSharedPreferenceChangeListener(listener);
                }
            };
        }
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

    private static EveExamModels.ExamSummary makeExamSummaryWithRules(
            String id, boolean omr, String wrongText, String blankText, double mpq, double dqPct, int extraMin) {
        return new EveExamModels.ExamSummary(
                id, "Exam " + id, 60, "General", 4, "1", wrongText, "", "live",
                0L, 1, "Test 1", 0, false, "", "", 0, "", "",
                java.util.Collections.emptyMap(), 1, "bilingual", 1, 0, "free", 0, "",
                true, true, true, true, "off", 0, java.util.Collections.emptyMap(), 30,
                4.0 * mpq, mpq, omr, blankText, dqPct, extraMin);
    }

    @Test
    public void w21b_authoritativePresenceDistinguishesExplicitFalseZeroMissingAndMalformed() throws Exception {
        // Exam defaults: OMR=true, wrong=1/3, blank=1/3, mpq=2, dq=15, extra=10
        EveExamModels.ExamSummary examOmrOn = makeExamSummaryWithRules("ex_1", true, "1/3", "1/3", 2.0, 15.0, 10);
        // Exam defaults: OMR=false, wrong=0, blank=0
        EveExamModels.ExamSummary examOmrOff = makeExamSummaryWithRules("ex_2", false, "0", "0", 1.0, 10.0, 0);

        // 1, 3, 4, 7: Authoritative OMR=false, wrong="0", blank=0 MUST override exam OMR=true, 1/3, 1/3
        JSONObject startOverrideOff = new JSONObject()
                .put("clientAttemptId", "cid_off")
                .put("startedAt", 1000L)
                .put("timeLimitSeconds", 1800)
                .put("remainingSeconds", 1800)
                .put("omrFifthOptionEnabled", false)
                .put("extraMinutesForE", 0)
                .put("markingRules", new JSONObject()
                        .put("questionCount", 4)
                        .put("totalMarks", 8)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1)
                        .put("wrongPenaltyNum", 0)
                        .put("wrongPenaltyDen", 1)
                        .put("wrongPenaltyText", "0")
                        .put("blankPenaltyNum", 0)
                        .put("blankPenaltyDen", 1)
                        .put("blankPenaltyText", "0")
                        .put("explicitEPenaltyNum", 0)
                        .put("explicitEPenaltyDen", 1)
                        .put("explicitEPenaltyText", "0")
                        .put("omrFifthOptionEnabled", false)
                        .put("extraMinutesForE", 0)
                        .put("disqualifyBlankPct", 10))
                .put("questions", new JSONArray());
        EveExamModels.StartAttemptResult parsedOff = EveExamRepository.parseStartAttemptResult(startOverrideOff, "ex_1");
        assertTrue(parsedOff.hasOmrFifthOptionFlag);
        assertFalse(parsedOff.omrFifthOptionEnabled);
        assertTrue(parsedOff.hasWrongPenaltyFlag);
        assertEquals("0", parsedOff.wrongPenaltyText);
        assertTrue(parsedOff.hasBlankPenaltyFlag);
        assertEquals("0", parsedOff.blankPenaltyText);
        assertFalse(parsedOff.hasMalformedMarkingRules);

        EveTestPlayerFragment.ResolvedPlayerRules resolvedOff =
                EveTestPlayerFragment.resolvePlayerRules(parsedOff, examOmrOn);
        assertFalse("explicit server false must override exam OMR=true", resolvedOff.omrFifthOptionEnabled);
        assertEquals("explicit server zero must override exam blank=1/3", "0", resolvedOff.blankPenaltyText);
        assertEquals("explicit server zero must override exam wrong=1/3", "0", resolvedOff.wrongPenaltyText);
        assertEquals(2.0, resolvedOff.marksPerQuestion, 0.0001);
        assertEquals(10.0, resolvedOff.disqualifyBlankPct, 0.0001);

        // 2, 5, 6: Exam OMR=false -> authoritative test OMR=true, explicitEPenalty=1/4, mpq=2, wrong=1/3
        JSONObject startOverrideOn = new JSONObject()
                .put("clientAttemptId", "cid_on")
                .put("startedAt", 1000L)
                .put("timeLimitSeconds", 4200)
                .put("baseTimeLimitMinutes", 60)
                .put("effectiveTimeLimitMinutes", 70)
                .put("effectiveTimeLimitSeconds", 4200)
                .put("remainingSeconds", 4200)
                .put("omrFifthOptionEnabled", true)
                .put("extraMinutesForE", 10)
                .put("markingRules", new JSONObject()
                        .put("questionCount", 4)
                        .put("totalMarks", 8)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1)
                        .put("wrongPenaltyNum", 1)
                        .put("wrongPenaltyDen", 3)
                        .put("wrongPenaltyText", "1/3")
                        .put("explicitEPenaltyNum", 1)
                        .put("explicitEPenaltyDen", 4)
                        .put("explicitEPenaltyText", "1/4")
                        .put("blankPenaltyNum", 1)
                        .put("blankPenaltyDen", 3)
                        .put("blankPenaltyText", "1/3")
                        .put("omrFifthOptionEnabled", true)
                        .put("extraMinutesForE", 10)
                        .put("disqualifyBlankPct", 12))
                .put("questions", new JSONArray());
        EveExamModels.StartAttemptResult parsedOn = EveExamRepository.parseStartAttemptResult(startOverrideOn, "ex_2");
        EveTestPlayerFragment.ResolvedPlayerRules resolvedOn =
                EveTestPlayerFragment.resolvePlayerRules(parsedOn, examOmrOff);
        assertTrue(resolvedOn.omrFifthOptionEnabled);
        assertEquals("1/4", resolvedOn.explicitEPenaltyText);
        assertEquals("1/3", resolvedOn.wrongPenaltyText);
        assertEquals(2.0, resolvedOn.marksPerQuestion, 0.0001);
        assertEquals(12.0, resolvedOn.disqualifyBlankPct, 0.0001);
        // Option E label must show explicit penalty ratio (NOT hardcoded 0 penalty)
        String labelEn = EveTestPlayerFragment.formatOptionELabel(false, resolvedOn.explicitEPenaltyText);
        String labelHi = EveTestPlayerFragment.formatOptionELabel(true, resolvedOn.explicitEPenaltyText);
        assertTrue(labelEn.contains("1/4") && !labelEn.contains("0 penalty"));
        assertTrue(labelHi.contains("1/4") && !labelHi.contains("0 penalty"));

        // 7: Missing fields on legacy response cleanly fall back to exam defaults
        JSONObject legacyStart = new JSONObject()
                .put("clientAttemptId", "cid_legacy")
                .put("startedAt", 1000L)
                .put("timeLimitSeconds", 3600)
                .put("questions", new JSONArray());
        EveExamModels.StartAttemptResult parsedLegacy = EveExamRepository.parseStartAttemptResult(legacyStart, "ex_1");
        assertFalse(parsedLegacy.hasOmrFifthOptionFlag);
        assertFalse(parsedLegacy.hasBlankPenaltyFlag);
        EveTestPlayerFragment.ResolvedPlayerRules resolvedLegacy =
                EveTestPlayerFragment.resolvePlayerRules(parsedLegacy, examOmrOn);
        assertTrue(resolvedLegacy.omrFifthOptionEnabled);
        assertEquals("1/3", resolvedLegacy.blankPenaltyText);

        // 8: Invalid rational denominator / conflict / malformed boolean MUST flag malformed
        JSONObject badDen = new JSONObject()
                .put("wrongPenaltyNum", 1)
                .put("wrongPenaltyDen", 0);
        EveExamModels.EffectiveMarkingRules rBadDen = EveExamRepository.parseEffectiveMarkingRules(badDen);
        assertNotNull(rBadDen);
        assertTrue(rBadDen.malformed);

        JSONObject badMpqDen = new JSONObject()
                .put("marksPerQuestionNum", 2)
                .put("marksPerQuestionDen", -1);
        assertTrue(EveExamRepository.parseEffectiveMarkingRules(badMpqDen).malformed);

        JSONObject conflictOmr = new JSONObject()
                .put("clientAttemptId", "cid_bad")
                .put("omrFifthOptionEnabled", true)
                .put("markingRules", new JSONObject().put("omrFifthOptionEnabled", false))
                .put("questions", new JSONArray());
        assertTrue(EveExamRepository.parseStartAttemptResult(conflictOmr, "ex_1").hasMalformedMarkingRules);

        JSONObject conflictWrong = new JSONObject()
                .put("wrongPenaltyNum", 1)
                .put("wrongPenaltyDen", 3)
                .put("wrongPenaltyText", "0");
        assertTrue(EveExamRepository.parseEffectiveMarkingRules(conflictWrong).malformed);
    }

    @Test
    public void w21b_timerParityOfflineBundlesLegacyCompatAndNoAnswerLeakage() throws Exception {
        // 9, 14, 17, 22: W2.1A download detail with 60 + 10 = 70m (4200s) + answer keys to be stripped
        JSONObject w21aDetail = new JSONObject()
                .put("id", "gt_w21b")
                .put("timeLimitMinutes", 60)
                .put("baseTimeLimitMinutes", 60)
                .put("extraMinutesForE", 10)
                .put("effectiveTimeLimitMinutes", 70)
                .put("effectiveTimeLimitSeconds", 4200)
                .put("omrFifthOptionEnabled", true)
                .put("markingRules", new JSONObject()
                        .put("questionCount", 2)
                        .put("totalMarks", 4)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1)
                        .put("wrongPenaltyNum", 1)
                        .put("wrongPenaltyDen", 3)
                        .put("wrongPenaltyText", "1/3")
                        .put("explicitEPenaltyNum", 1)
                        .put("explicitEPenaltyDen", 4)
                        .put("explicitEPenaltyText", "1/4")
                        .put("blankPenaltyNum", 1)
                        .put("blankPenaltyDen", 3)
                        .put("blankPenaltyText", "1/3")
                        .put("omrFifthOptionEnabled", true)
                        .put("extraMinutesForE", 10)
                        .put("disqualifyBlankPct", 10))
                .put("questions", new JSONArray()
                        .put(new JSONObject()
                                .put("id", "gt_w21b_0")
                                .put("questionText", "Q1")
                                .put("optionA", "A").put("optionB", "B").put("optionC", "C").put("optionD", "D")
                                .put("correctAnswer", "B")
                                .put("explanation", "Secret explanation"))
                        .put(new JSONObject()
                                .put("id", "gt_w21b_1")
                                .put("questionText", "Q2")
                                .put("optionA", "A").put("optionB", "B").put("optionC", "C").put("optionD", "D")
                                .put("correct_answer", "C")
                                .put("explanationHi", "Secret Hindi")));

        JSONObject bundle = EveExamRepository.buildOfflineBundleJson(
                "ex_w21b__gt_w21b", "ex_w21b", "gt_w21b", w21aDetail, 45, false, 123456L);
        assertEquals(4200, bundle.getInt("timeLimitSeconds")); // NOT 4800 (no double extraMinutesForE!)
        assertEquals(60, bundle.getInt("baseTimeLimitMinutes"));
        assertEquals(70, bundle.getInt("effectiveTimeLimitMinutes"));
        assertEquals(4200, bundle.getInt("effectiveTimeLimitSeconds"));
        assertEquals(true, bundle.getBoolean("omrFifthOptionEnabled"));
        assertEquals("1/4", bundle.getString("explicitEPenaltyText"));
        // 22: No answer-key or explanation leakage anywhere in offline payload
        String bundleStr = bundle.toString();
        assertFalse(bundleStr.contains("Secret explanation"));
        assertFalse(bundleStr.contains("Secret Hindi"));
        assertFalse(bundleStr.contains("correctAnswer"));
        assertFalse(bundleStr.contains("correct_answer"));

        storage.saveOfflineTest("ex_w21b__gt_w21b", bundleStr);
        EveBackendClient offlineClient = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("offline");
        });
        EveExamRepository repo = new EveExamRepository(offlineClient, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> "uid_alice");
        EveExamModels.StartAttemptResult reopened = repo.loadOfflineStartResult("ex_w21b__gt_w21b", "ex_w21b", "gt_w21b");
        assertNotNull(reopened);
        assertEquals(4200, reopened.timeLimitSeconds);
        assertEquals(60, reopened.baseTimeLimitMinutes);
        assertEquals(70, reopened.effectiveTimeLimitMinutes);
        assertTrue(reopened.omrFifthOptionEnabled);
        assertEquals("1/4", reopened.explicitEPenaltyText);
        assertEquals("gt_w21b_0", reopened.questions.get(0).id);
        assertEquals("gt_w21b_1", reopened.questions.get(1).id);

        // Reconstruction helpers preserve every field
        EveExamModels.StartAttemptResult copy = reopened.withClientAttemptId("stable_cid_7");
        assertEquals("stable_cid_7", copy.clientAttemptId);
        assertEquals("1/4", copy.explicitEPenaltyText);
        assertEquals(4200, copy.effectiveTimeLimitSeconds);
        assertTrue(copy.hasOmrFifthOptionFlag);

        // 10: OMR disabled => extraMinutesForE zeroed and no extra duration added
        JSONObject disabledDetail = new JSONObject(w21aDetail.toString())
                .put("id", "gt_dis")
                .put("baseTimeLimitMinutes", 60)
                .put("effectiveTimeLimitMinutes", 60)
                .put("effectiveTimeLimitSeconds", 3600)
                .put("extraMinutesForE", 0)
                .put("omrFifthOptionEnabled", false);
        disabledDetail.getJSONObject("markingRules").put("omrFifthOptionEnabled", false).put("extraMinutesForE", 10);
        JSONObject disabledBundle = EveExamRepository.buildOfflineBundleJson(
                "ex_w21b__gt_dis", "ex_w21b", "gt_dis", disabledDetail, 90, true, 123456L);
        assertEquals(3600, disabledBundle.getInt("timeLimitSeconds"));
        assertFalse(disabledBundle.getBoolean("omrFifthOptionEnabled"));
        assertEquals(0, disabledBundle.getInt("extraMinutesForE"));

        // 11: Untimed paper with explicit zero duration must NOT inherit fallbackTimeLimitMinutes
        JSONObject untimedDetail = new JSONObject(disabledDetail.toString())
                .put("timeLimitMinutes", 0)
                .put("baseTimeLimitMinutes", 0)
                .put("effectiveTimeLimitMinutes", 0)
                .put("effectiveTimeLimitSeconds", 0);
        JSONObject untimedBundle = EveExamRepository.buildOfflineBundleJson(
                "ex_w21b__gt_untimed", "ex_w21b", "gt_untimed", untimedDetail, 60, false, 123456L);
        assertEquals(0, untimedBundle.getInt("timeLimitSeconds"));

        // 12: Expired session with explicit remainingSeconds = 0 stays 0
        JSONObject expJson = new JSONObject()
                .put("clientAttemptId", "cid_zero_rem")
                .put("timeLimitSeconds", 4200)
                .put("remainingSeconds", 0)
                .put("questions", new JSONArray());
        EveExamModels.StartAttemptResult expRes = EveExamRepository.parseStartAttemptResult(expJson, "ex_w21b");
        assertEquals(0, EveTestPlayerFragment.resolveInitialRemainingSeconds(
                expRes.timeLimitSeconds, expRes.remainingSeconds, expRes.hasRemainingSeconds));

        // 15: Legacy v1 offline bundle without nested markingRules remains compatible
        JSONObject v1Bundle = new JSONObject()
                .put("attemptKey", "ex_v1__gt_v1")
                .put("sourceExamId", "ex_v1")
                .put("generatedTestId", "gt_v1")
                .put("timeLimitSeconds", 1500)
                .put("omrFifthOptionEnabled", false)
                .put("marksPerQuestion", 2.0)
                .put("wrongPenaltyText", "0")
                .put("blankPenaltyText", "0")
                .put("disqualifyBlankPct", 10.0)
                .put("questions", new JSONArray().put(new JSONObject()
                        .put("id", "gt_v1_0")
                        .put("questionText", "V1 Q")
                        .put("optionA", "A").put("optionB", "B").put("optionC", "C").put("optionD", "D")));
        storage.saveOfflineTest("ex_v1__gt_v1", v1Bundle.toString());
        EveExamModels.StartAttemptResult v1Reopened = repo.loadOfflineStartResult("ex_v1__gt_v1", "ex_v1", "gt_v1");
        assertNotNull(v1Reopened);
        assertEquals(1500, v1Reopened.timeLimitSeconds);
        assertFalse(v1Reopened.omrFifthOptionEnabled);
        assertEquals("0", v1Reopened.wrongPenaltyText);
        assertEquals(2.0, v1Reopened.marksPerQuestion, 0.0001);
        assertTrue(v1Reopened.hasOmrFifthOptionFlag);

        // Malformed server markingRules rejected by offline bundle builder
        JSONObject malformedDetail = new JSONObject(w21aDetail.toString());
        malformedDetail.getJSONObject("markingRules").put("wrongPenaltyDen", 0);
        boolean threw = false;
        try {
            EveExamRepository.buildOfflineBundleJson(
                    "ex_w21b__gt_bad", "ex_w21b", "gt_bad", malformedDetail, 60, false, 123456L);
        } catch (IllegalStateException expected) {
            threw = true;
        }
        assertTrue("malformed rules must not be saved into offline bundle", threw);
    }

    @Test
    public void w21b_disabledOptionEDraftIncompatibilityAndSubmitWarnings() {
        // 16: Restored disabled Option E detected & preserved without silent drop
        java.util.Map<String, String> picks = new java.util.LinkedHashMap<>();
        picks.put("gt_1_0", "A");
        picks.put("gt_1_1", "E");
        picks.put("gt_1_2", "e");
        java.util.Set<String> incompat = EveTestPlayerFragment.findIncompatibleOptionEQuestionIds(picks, false);
        assertEquals(2, incompat.size());
        assertTrue(incompat.contains("gt_1_1"));
        assertTrue(incompat.contains("gt_1_2"));
        assertEquals(3, picks.size()); // original draft map untouched!
        assertTrue(EveTestPlayerFragment.findIncompatibleOptionEQuestionIds(picks, true).isEmpty());

        // Submit warning distinguishes explicit Option E (non-zero ratio) vs completely blank + strict > limit
        String warn = EveTestPlayerFragment.buildOmrSubmitWarningText(true, 10, 2, 3, 10.0, "1/3", "1/4");
        assertTrue(warn.contains("Option E selected on 3 question(s)"));
        assertTrue(warn.contains("1/4"));
        assertTrue(warn.contains("OMR Disqualification Warning: 2 question(s)"));
        assertTrue(warn.contains("1/3"));

        // Exact boundary 10.0% is NOT > 10.0% (strict comparison preserved)
        String boundaryWarn = EveTestPlayerFragment.buildOmrSubmitWarningText(true, 10, 1, 0, 10.0, "0", "0");
        assertFalse(boundaryWarn.contains("Disqualification Warning"));
        assertTrue(boundaryWarn.isEmpty());

        // Zero-penalty explicit E warning
        String zeroEWarn = EveTestPlayerFragment.buildOmrSubmitWarningText(true, 10, 0, 2, 10.0, "1/3", "0");
        assertTrue(zeroEWarn.contains("0 penalty"));
        assertFalse(zeroEWarn.contains("Disqualification Warning"));
    }

    @Test
    public void w21b_resultBreakdownSeparatesExplicitEDeductionHonorsZeroAndHandlesLegacy() throws Exception {
        // 13, 18, 19: Negative score, frozen wrongPenaltyText="0" overrides exam 1/3, separate explicit E & blank deductions
        EveExamModels.ExamSummary mutatedExam = makeExamSummaryWithRules("ex_mut", true, "1/3", "1/3", 2.0, 10.0, 10);
        JSONObject negWithE = new JSONObject()
                .put("attemptId", "att_e")
                .put("examId", "ex_mut__gt_1")
                .put("score", -1.67)
                .put("maxScore", 8.0)
                .put("positiveTotal", 0.0)
                .put("wrongPenaltyTotal", 0.67)
                .put("explicitEPenaltyTotal", 1.0)
                .put("blankPenaltyTotal", 0.0)
                .put("total", 4)
                .put("correct", 0)
                .put("wrong", 1)
                .put("unattempted", 3)
                .put("explicitECount", 2)
                .put("unmarkedCount", 1)
                .put("disqualifiedBlankRule", true)
                .put("markingRulesSnapshot", new JSONObject()
                        .put("questionCount", 4)
                        .put("totalMarks", 8)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1)
                        .put("wrongPenaltyNum", 1)
                        .put("wrongPenaltyDen", 3)
                        .put("wrongPenaltyText", "1/3")
                        .put("explicitEPenaltyNum", 1)
                        .put("explicitEPenaltyDen", 4)
                        .put("explicitEPenaltyText", "1/4")
                        .put("blankPenaltyNum", 0)
                        .put("blankPenaltyDen", 1)
                        .put("blankPenaltyText", "0")
                        .put("omrFifthOptionEnabled", true)
                        .put("disqualifyBlankPct", 10))
                .put("answers", new JSONArray());
        EveExamModels.AttemptResult parsedE = EveExamRepository.parseAttemptResult(
                negWithE, "ex_mut__gt_1", "Mock", "General", "Alice");
        assertNotNull(parsedE);
        assertEquals(-1.67, parsedE.score, 0.0001);
        assertEquals(1.0, parsedE.explicitEPenaltyTotal, 0.0001);
        assertTrue(parsedE.hasExplicitEPenaltyTotal);
        EveResultDetailFragment.MarkingBreakdown mbE = EveResultDetailFragment.computeMarkingBreakdown(parsedE, mutatedExam);
        assertEquals(0.67, mbE.wrongDeduction, 0.0001);
        assertEquals(1.0, mbE.explicitEDeduction, 0.0001);
        assertEquals(0.0, mbE.blankDeduction, 0.0001);
        assertEquals(1.67, mbE.negativeDeduction, 0.0001);
        assertTrue(mbE.negativeRuleLabel.contains("-1/4 / Option E"));

        // Frozen wrongPenaltyText="0" must NEVER fall back to mutated exam's negativeMarkingText="1/3"
        JSONObject frozenZero = new JSONObject(negWithE.toString())
                .put("score", 0.0)
                .put("positiveTotal", 0.0)
                .put("wrongPenaltyTotal", 0.0)
                .put("explicitEPenaltyTotal", 0.0)
                .put("blankPenaltyTotal", 0.0)
                .put("explicitECount", 0)
                .put("unmarkedCount", 0)
                .put("disqualifiedBlankRule", false);
        frozenZero.getJSONObject("markingRulesSnapshot")
                .put("wrongPenaltyNum", 0)
                .put("wrongPenaltyDen", 1)
                .put("wrongPenaltyText", "0")
                .put("explicitEPenaltyNum", 0)
                .put("explicitEPenaltyDen", 1)
                .put("explicitEPenaltyText", "0");
        EveExamModels.AttemptResult parsedZero = EveExamRepository.parseAttemptResult(
                frozenZero, "ex_mut__gt_1", "Mock", "General", "Alice");
        EveResultDetailFragment.MarkingBreakdown mbZero = EveResultDetailFragment.computeMarkingBreakdown(parsedZero, mutatedExam);
        assertEquals(0.0, mbZero.netScore, 0.0001);
        assertEquals("No negative marking", mbZero.negativeRuleLabel);

        // 20: Legacy OMR attempt missing explicitEPenaltyTotal & wrongPenaltyTotal must NOT attribute E deduction to wrong
        JSONObject legacyMissingDed = new JSONObject()
                .put("attemptId", "att_leg")
                .put("examId", "ex_mut__gt_1")
                .put("score", 1.0)
                .put("total", 4)
                .put("correct", 1)
                .put("wrong", 1)
                .put("unattempted", 2)
                .put("explicitECount", 2)
                .put("markingRulesSnapshot", new JSONObject()
                        .put("omrFifthOptionEnabled", true)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1))
                .put("answers", new JSONArray());
        EveExamModels.AttemptResult parsedLeg = EveExamRepository.parseAttemptResult(
                legacyMissingDed, "ex_mut__gt_1", "Mock", "General", "Alice");
        EveResultDetailFragment.MarkingBreakdown mbLeg = EveResultDetailFragment.computeMarkingBreakdown(parsedLeg, mutatedExam);
        assertTrue(mbLeg.isLegacyFallback);
        assertFalse(mbLeg.hasAuthoritativeExplicitEPenalty);
        assertEquals(0.0, mbLeg.wrongDeduction, 0.0001);

        // 21: validateAuthoritativeSubmitData rejects negative/NaN explicitEPenaltyTotal while accepting valid 0 & non-zero
        JSONObject validSubmit = validZeroScoreResponse("ex1", "att_e_ok").getJSONObject("data")
                .put("explicitEPenaltyTotal", 0.5);
        assertNull(EveExamRepository.validateAuthoritativeSubmitData(validSubmit, "ex1"));
        JSONObject badSubmit = new JSONObject(validSubmit.toString()).put("explicitEPenaltyTotal", -0.5);
        assertNotNull(EveExamRepository.validateAuthoritativeSubmitData(badSubmit, "ex1"));
    }

    @Test
    public void w21bFinal_exactDeadlineExpiryAndUntimedAndIncompatibleOptionEFreeze() throws Exception {
        // 4, 7: Before deadline (14_999ms < 15_000ms) -> editable (allows valid pre-expiry Option E correction)
        assertFalse(EveTestPlayerFragment.isTimedExamExpired(60, 5, 10_000L, 14_999L));
        // Exact deadline (15_000ms) and after deadline but before next 1000ms tick (15_250ms) -> EXPIRED immediately
        assertTrue(EveTestPlayerFragment.isTimedExamExpired(60, 5, 10_000L, 15_000L));
        assertTrue(EveTestPlayerFragment.isTimedExamExpired(60, 5, 10_000L, 15_250L));
        // 8: Untimed exam NEVER expires regardless of elapsed time or remaining=0
        assertFalse(EveTestPlayerFragment.isTimedExamExpired(0, 0, 10_000L, 999_999_999L));
        assertFalse(EveTestPlayerFragment.isTimedExamExpired(0, 0, 0L, 100_000L));
        // 9: Process restart with timed draft at remainingSeconds == 0 -> immediately expired on restore
        assertTrue(EveTestPlayerFragment.isTimedExamExpired(1800, 0, 500_000L, 500_001L));

        // 1, 18: Expired draft with disabled restored Option E freezes verbatim without dropping E
        List<EveExamModels.TestQuestion> qs = java.util.Arrays.asList(
                new EveExamModels.TestQuestion("gt_1_0", "ex_1", 1, "Q1", "प्र1", "A", "B", "C", "D", "", "", "", "", "T", ""),
                new EveExamModels.TestQuestion("gt_1_1", "ex_1", 2, "Q2", "प्र2", "A", "B", "C", "D", "", "", "", "", "T", ""));
        Map<String, String> mutablePicks = new java.util.LinkedHashMap<>();
        mutablePicks.put("gt_1_0", "E");
        mutablePicks.put("gt_1_1", "B");
        Set<String> mutableBookmarks = new java.util.LinkedHashSet<>();
        mutableBookmarks.add("gt_1_1");
        Set<String> mutableReview = new java.util.LinkedHashSet<>();
        mutableReview.add("gt_1_0");
        Map<String, Integer> mutableTimes = new java.util.HashMap<>();
        mutableTimes.put("gt_1_0", 42);
        Map<String, String> mutableFirst = new java.util.HashMap<>();
        mutableFirst.put("gt_1_1", "B");
        Set<String> incompat = EveTestPlayerFragment.findIncompatibleOptionEQuestionIds(mutablePicks, false);
        assertEquals(1, incompat.size());

        EveTestPlayerFragment.FinalizationCoordinator coord = new EveTestPlayerFragment.FinalizationCoordinator();
        EveTestPlayerFragment.FinalizationSnapshot frozen = coord.freezeOnce(
                new EveTestPlayerFragment.FinalizationSnapshot(
                        "ex_1__gt_1", "cid_exp_e", "Exam 1", "General",
                        0, "uid_alice", 7L, 1234L, 0, true, true, false,
                        qs, mutablePicks, mutableBookmarks, mutableReview, mutableTimes, mutableFirst, incompat));

        // 2, 3, 18: Later mutations (selection/clear/bookmark/review/time) MUST NOT alter frozen snapshot
        mutablePicks.put("gt_1_0", "A");
        mutablePicks.remove("gt_1_1");
        mutableBookmarks.clear();
        mutableReview.clear();
        mutableTimes.put("gt_1_0", 999);
        assertTrue(coord.isFinalized());
        assertTrue(frozen.hasIncompatibleOptionE);
        assertTrue(frozen.expiredAtFreeze);
        assertEquals(0, frozen.remainingSecondsAtFreeze);
        assertEquals("cid_exp_e", frozen.clientAttemptId);
        assertEquals("uid_alice", frozen.ownerUid);
        assertEquals("E", frozen.selectedAnswers.get("gt_1_0"));
        assertEquals("B", frozen.selectedAnswers.get("gt_1_1"));
        assertTrue(frozen.bookmarkedIds.contains("gt_1_1"));
        assertTrue(frozen.markedForReview.contains("gt_1_0"));
        assertEquals(Integer.valueOf(42), frozen.perQuestionSeconds.get("gt_1_0"));
        assertEquals(1, frozen.incompatibleOptionEIds.size());
    }

    @Test
    public void w21bFinal_concurrentManualAndExpiryRaceFreezeAndSerializeExactlyOnce() throws Exception {
        // 5, 6, 10, 17: Simultaneous manual submit and timer expiry race with CountDownLatch barrier
        EveTestPlayerFragment.FinalizationCoordinator coord = new EveTestPlayerFragment.FinalizationCoordinator();
        List<EveExamModels.TestQuestion> qs = java.util.Collections.singletonList(
                new EveExamModels.TestQuestion("q_r_0", "ex_r", 1, "Q", "", "A", "B", "C", "D", "", "", "", "", "", ""));
        Map<String, String> p1 = java.util.Collections.singletonMap("q_r_0", "A");
        Map<String, String> p2 = java.util.Collections.singletonMap("q_r_0", "C");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger serWinners = new AtomicInteger(0);
        AtomicReference<EveTestPlayerFragment.FinalizationSnapshot> snap1 = new AtomicReference<>();
        AtomicReference<EveTestPlayerFragment.FinalizationSnapshot> snap2 = new AtomicReference<>();

        Thread tManual = new Thread(() -> {
            ready.countDown();
            try { go.await(); } catch (InterruptedException ignored) {}
            snap1.set(coord.freezeOnce(new EveTestPlayerFragment.FinalizationSnapshot(
                    "ex_r__t1", "cid_race_1", "Race", "General",
                    0, "uid_alice", 1L, 100L, 2, false, false, false,
                    qs, p1, null, null, null, null, null)));
            if (coord.tryBeginSerialization()) serWinners.incrementAndGet();
            done.countDown();
        }, "manual_submit");

        Thread tExpiry = new Thread(() -> {
            ready.countDown();
            try { go.await(); } catch (InterruptedException ignored) {}
            snap2.set(coord.freezeOnce(new EveTestPlayerFragment.FinalizationSnapshot(
                    "ex_r__t1", "cid_race_2", "Race", "General",
                    0, "uid_alice", 1L, 100L, 0, true, true, false,
                    qs, p2, null, null, null, null, null)));
            if (coord.tryBeginSerialization()) serWinners.incrementAndGet();
            done.countDown();
        }, "timer_expiry");

        tManual.start();
        tExpiry.start();
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));

        // Exact-once winner: both threads receive the exact same immutable snapshot & only 1 begins serialization
        assertTrue(snap1.get() == snap2.get());
        assertEquals(1, serWinners.get());
        assertTrue(coord.isFinalized());
    }

    @Test
    public void w21bFinal_serializationFailurePreservesFinalizedSnapshotAndAllowsCleanRetry() throws Exception {
        // 13, 14: Bad question ID causes serialization failure; finalized state & snapshot remain intact for retry
        EveTestPlayerFragment.FinalizationCoordinator coord = new EveTestPlayerFragment.FinalizationCoordinator();
        List<EveExamModels.TestQuestion> badQs = java.util.Collections.singletonList(
                new EveExamModels.TestQuestion("", "ex_s", 1, "Broken", "", "A", "B", "C", "D", "", "", "", "", "", ""));
        coord.freezeOnce(new EveTestPlayerFragment.FinalizationSnapshot(
                "ex_s__t1", "cid_fail_ser", "SerFail", "General",
                0, "uid_alice", 1L, 100L, 0, true, true, false,
                badQs, java.util.Collections.emptyMap(), null, null, null, null, null));

        assertTrue(coord.tryBeginSerialization());
        boolean threw = false;
        try {
            EveTestPlayerFragment.serializeFinalizationSnapshot(coord.getSnapshot());
        } catch (IllegalStateException expected) {
            threw = true;
            coord.markSerializationFailed(expected.getMessage());
        }
        assertTrue(threw);
        assertTrue("finalized attempt must NEVER reopen after serialization failure", coord.isFinalized());
        assertFalse(coord.isSerializationInFlight());
        assertEquals("cid_fail_ser", coord.getSnapshot().clientAttemptId);
        // Retry allowed cleanly without discarding snapshot
        assertTrue(coord.tryBeginSerialization());
        assertFalse("second concurrent retry rejected while in flight", coord.tryBeginSerialization());
    }

    @Test
    public void w21bFinal_500QuestionBilingualSnapshotSerializesOffMainThreadWithoutMutationsOrAccountLeak() throws Exception {
        // 12, 15, 16, 17, 18: 500 bilingual questions serialized off-main on EveStorage serial queue
        final int N = 500;
        List<EveExamModels.TestQuestion> qs = new ArrayList<>(N);
        Map<String, String> picks = new java.util.LinkedHashMap<>();
        Set<String> bookmarks = new java.util.LinkedHashSet<>();
        Set<String> review = new java.util.LinkedHashSet<>();
        Map<String, Integer> times = new java.util.HashMap<>();
        for (int i = 0; i < N; i++) {
            String qid = "gt_500_" + i;
            qs.add(new EveExamModels.TestQuestion(
                    qid, "ex_500", i + 1,
                    "English question " + i,
                    "हिन्दी प्रश्न " + i,
                    "Opt A", "Opt B", "Opt C", "Opt D",
                    "विकल्प क", "विकल्प ख", "विकल्प ग", "विकल्प घ",
                    "Polity", ""));
            picks.put(qid, (i % 4 == 0) ? "A" : (i % 4 == 1 ? "B" : (i % 4 == 2 ? "C" : "")));
            if (i % 5 == 0) bookmarks.add(qid);
            if (i % 7 == 0) review.add(qid);
            times.put(qid, i % 30);
        }

        EveTestPlayerFragment.FinalizationCoordinator coord = new EveTestPlayerFragment.FinalizationCoordinator();
        EveTestPlayerFragment.FinalizationSnapshot snap = coord.freezeOnce(
                new EveTestPlayerFragment.FinalizationSnapshot(
                        "ex_500__gt_500", "cid_500_offmain", "Heavy 500", "General",
                        0, "uid_alice", 3L, 5000L, 0, true, true, false,
                        qs, picks, bookmarks, review, times, null, null));

        // Mutate every source collection immediately after freeze
        picks.clear();
        bookmarks.clear();
        review.clear();
        times.clear();
        qs.clear();

        final long mainThreadId = Thread.currentThread().getId();
        final AtomicReference<Long> workerThreadId = new AtomicReference<>(-1L);
        final AtomicReference<JSONArray> serializedRef = new AtomicReference<>();
        final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);

        assertTrue(coord.tryBeginSerialization());
        storage.runOnStorageQueue(() -> {
            workerThreadId.set(Thread.currentThread().getId());
            try {
                JSONArray arr = EveTestPlayerFragment.serializeFinalizationSnapshot(snap);
                coord.markSerializationSucceeded(arr);
                serializedRef.set(arr);
            } catch (Throwable t) {
                coord.markSerializationFailed(t.getMessage());
                errorRef.set(t);
            } finally {
                latch.countDown();
            }
        });

        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertNull(errorRef.get());
        assertNotNull(serializedRef.get());
        assertNotEquals("JSON serialization MUST execute off the main thread", mainThreadId, workerThreadId.get().longValue());
        assertEquals(N, serializedRef.get().length());
        JSONObject first = serializedRef.get().getJSONObject(0);
        JSONObject last = serializedRef.get().getJSONObject(N - 1);
        assertEquals("gt_500_0", first.getString("questionId"));
        assertEquals("A", first.getString("selected"));
        assertTrue(first.getBoolean("isBookmarked"));
        assertTrue(first.getBoolean("markedForReview"));
        assertEquals("gt_500_499", last.getString("questionId"));
        assertEquals("", last.getString("selected"));

        // Duplicate serialize attempt after success is rejected (exact-once)
        assertFalse(coord.tryBeginSerialization());

        // 12: Account switch check aborts before pending/POST when owner or generation changed
        EveBackendClient dummy = new EveBackendClient("https://mock.eve.test", (m, u, t, b) -> {
            throw new IOException("must not POST on switched account");
        });
        EveExamRepository repo = new EveExamRepository(dummy, null, false, cb -> cb.onComplete("tok", ""), storage);
        repo.setOwnerUidProviderForTest(acc -> "uid_bob");
        assertNotEquals(snap.ownerUid, repo.resolveOwnerUidForAccount(snap.accountSlot));
        assertEquals(0, storage.listPendingSubmitRecordsForOwnerAndAttemptChecked("uid_bob", snap.attemptKey).records.size());
    }

    private static EveTestPlayerFragment.DraftSnapshot makeDraftSnapshotForTest(
            long seq, String key, String owner, long gen, String cid, Map<String, String> picks, boolean finalized) {
        return new EveTestPlayerFragment.DraftSnapshot(
                seq, key, owner, 0, gen, cid, 0, 0, 600, 0, 1000L, 2000L, 1000L,
                finalized, false, "FINALIZED_PENDING", false,
                picks, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }

    private Context makeControllableDraftContext(
            final SharedPreferences delegate,
            final AtomicBoolean failCommit,
            final AtomicBoolean throwCommit) {
        return new ContextWrapper(appContext) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                if (!"eve_test_drafts".equals(name)) {
                    return delegate;
                }
                return new SharedPreferences() {
                    @Override public Map<String, ?> getAll() { return delegate.getAll(); }
                    @Override public String getString(String key, String defValue) { return delegate.getString(key, defValue); }
                    @Override public Set<String> getStringSet(String key, Set<String> defValues) { return delegate.getStringSet(key, defValues); }
                    @Override public int getInt(String key, int defValue) { return delegate.getInt(key, defValue); }
                    @Override public long getLong(String key, long defValue) { return delegate.getLong(key, defValue); }
                    @Override public float getFloat(String key, float defValue) { return delegate.getFloat(key, defValue); }
                    @Override public boolean getBoolean(String key, boolean defValue) { return delegate.getBoolean(key, defValue); }
                    @Override public boolean contains(String key) { return delegate.contains(key); }
                    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { delegate.registerOnSharedPreferenceChangeListener(l); }
                    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { delegate.unregisterOnSharedPreferenceChangeListener(l); }
                    @Override public Editor edit() {
                        final Editor real = delegate.edit();
                        return new Editor() {
                            @Override public Editor putString(String k, String v) { real.putString(k, v); return this; }
                            @Override public Editor putStringSet(String k, Set<String> v) { real.putStringSet(k, v); return this; }
                            @Override public Editor putInt(String k, int v) { real.putInt(k, v); return this; }
                            @Override public Editor putLong(String k, long v) { real.putLong(k, v); return this; }
                            @Override public Editor putFloat(String k, float v) { real.putFloat(k, v); return this; }
                            @Override public Editor putBoolean(String k, boolean v) { real.putBoolean(k, v); return this; }
                            @Override public Editor remove(String k) { real.remove(k); return this; }
                            @Override public Editor clear() { real.clear(); return this; }
                            @Override public void apply() { real.apply(); }
                            @Override public boolean commit() {
                                if (throwCommit.get()) {
                                    throw new RuntimeException("Injected SharedPreferences commit exception");
                                }
                                if (failCommit.get()) {
                                    return false;
                                }
                                return real.commit();
                            }
                        };
                    }
                };
            }
        };
    }

    @Test
    public void w21bClosure_checkedFinalizedDraftDurabilityRetryNullAndExceptions() throws Exception {
        final SharedPreferences realPrefs = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        realPrefs.edit().clear().commit();
        final AtomicBoolean failCommit = new AtomicBoolean(true);
        final AtomicBoolean throwCommit = new AtomicBoolean(false);
        final AtomicBoolean cleared = new AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicLong lastSeq = new java.util.concurrent.atomic.AtomicLong(0L);
        final Context ctrlCtx = makeControllableDraftContext(realPrefs, failCommit, throwCommit);

        List<EveExamModels.TestQuestion> qs = Collections.singletonList(
                new EveExamModels.TestQuestion("gt_d_0", "ex_d", 1, "Q", "", "A", "B", "C", "D", "", "", "", "", "", ""));
        Map<String, String> picks = new java.util.LinkedHashMap<>();
        picks.put("gt_d_0", "E");
        Set<String> incompat = EveTestPlayerFragment.findIncompatibleOptionEQuestionIds(picks, false);

        EveTestPlayerFragment.FinalizationCoordinator coord = new EveTestPlayerFragment.FinalizationCoordinator();
        EveTestPlayerFragment.FinalizationSnapshot frozen = coord.freezeOnce(
                new EveTestPlayerFragment.FinalizationSnapshot(
                        "ex_d__gt_d", "cid_dur_1", "Exam D", "General",
                        0, "uid_alice", 5L, 1000L, 0, true, true, false,
                        qs, picks, null, null, null, null, incompat));
        assertTrue(frozen.hasIncompatibleOptionE);

        // 3: Null snapshot & unavailable storage (ctx == null) report honest failure
        EveTestPlayerFragment.DraftWriteResult nullSnapRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, null, true, cleared::get, lastSeq, (s, o, g) -> true, 1);
        assertFalse(nullSnapRes.ok);
        EveTestPlayerFragment.DraftSnapshot s1 = makeDraftSnapshotForTest(
                1L, "k_dur", "uid_alice", 5L, "cid_dur_1", frozen.selectedAnswers, true);
        EveTestPlayerFragment.DraftWriteResult nullCtxRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                null, s1, true, cleared::get, lastSeq, (s, o, g) -> true, 1);
        assertFalse(nullCtxRes.ok);

        coord.markDraftSaveUnavailable("Storage unavailable");
        assertEquals(EveTestPlayerFragment.FinalizedDraftStatus.SAVE_FAILED, coord.getDraftStatus());

        // 1, 2, 4: Failed commit returns ok=false -> SAVE_FAILED (never claims saved, Option E preserved!)
        assertTrue(coord.tryBeginDraftSave(1L));
        assertEquals(EveTestPlayerFragment.FinalizedDraftStatus.SAVING, coord.getDraftStatus());
        // 5: Duplicate begin while SAVING rejected; stale completion seq ignored
        assertFalse(coord.tryBeginDraftSave(2L));
        assertFalse(coord.completeDraftSave(99L, true, false, ""));
        assertEquals(EveTestPlayerFragment.FinalizedDraftStatus.SAVING, coord.getDraftStatus());

        EveTestPlayerFragment.DraftWriteResult failRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, s1, true, cleared::get, lastSeq, (s, o, g) -> true, 1);
        assertFalse(failRes.ok);
        assertFalse(failRes.staleOrCleared);
        assertTrue(coord.completeDraftSave(failRes.writeSeq, failRes.ok, failRes.staleOrCleared, failRes.errorMessage));
        assertEquals(EveTestPlayerFragment.FinalizedDraftStatus.SAVE_FAILED, coord.getDraftStatus());
        assertEquals("", realPrefs.getString("k_dur", ""));
        assertTrue(coord.isFinalized());
        assertEquals("E", coord.getSnapshot().selectedAnswers.get("gt_d_0"));

        // Exception during commit also produces honest SAVE_FAILED
        throwCommit.set(true);
        assertTrue(coord.tryBeginDraftSave(2L));
        EveTestPlayerFragment.DraftSnapshot s2 = makeDraftSnapshotForTest(
                2L, "k_dur", "uid_alice", 5L, "cid_dur_1", frozen.selectedAnswers, true);
        EveTestPlayerFragment.DraftWriteResult exRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, s2, true, cleared::get, lastSeq, (s, o, g) -> true, 1);
        assertFalse(exRes.ok);
        assertTrue(coord.completeDraftSave(exRes.writeSeq, exRes.ok, exRes.staleOrCleared, exRes.errorMessage));
        assertEquals(EveTestPlayerFragment.FinalizedDraftStatus.SAVE_FAILED, coord.getDraftStatus());

        // 1, 2: Retry with exact same frozen snapshot/owner/cid succeeds -> SAVED_DURABLY
        throwCommit.set(false);
        failCommit.set(false);
        assertTrue(coord.tryBeginDraftSave(3L));
        EveTestPlayerFragment.DraftSnapshot s3 = makeDraftSnapshotForTest(
                3L, "k_dur", "uid_alice", 5L, "cid_dur_1", frozen.selectedAnswers, true);
        EveTestPlayerFragment.DraftWriteResult okRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, s3, true, cleared::get, lastSeq, (s, o, g) -> true, 1);
        assertTrue(okRes.ok);
        assertFalse(okRes.staleOrCleared);
        assertTrue(coord.completeDraftSave(okRes.writeSeq, okRes.ok, okRes.staleOrCleared, okRes.errorMessage));
        assertEquals(EveTestPlayerFragment.FinalizedDraftStatus.SAVED_DURABLY, coord.getDraftStatus());
        assertEquals(3L, coord.getConfirmedDraftWriteSeq());

        JSONObject persisted = new JSONObject(realPrefs.getString("k_dur", "{}"));
        assertEquals("uid_alice", persisted.getString("ownerUid"));
        assertEquals("cid_dur_1", persisted.getString("clientAttemptId"));
        assertTrue(persisted.getBoolean("attemptFinalized"));
        assertFalse(persisted.getBoolean("pendingSavedDurably")); // strictly distinct!
        assertEquals("E", persisted.getJSONObject("picks").getString("gt_d_0"));
    }

    @Test
    public void w21bClosure_accountSwitchAndClearedDraftBlockStaleAndResurrectingWrites() throws Exception {
        final SharedPreferences realPrefs = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        realPrefs.edit().clear().commit();
        final AtomicBoolean failCommit = new AtomicBoolean(false);
        final AtomicBoolean throwCommit = new AtomicBoolean(false);
        final Context ctrlCtx = makeControllableDraftContext(realPrefs, failCommit, throwCommit);
        final java.util.concurrent.atomic.AtomicLong lastSeq = new java.util.concurrent.atomic.AtomicLong(5L);

        // 6: Account switch during persistence -> staleOrCleared=true, zero writes under wrong account
        EveTestPlayerFragment.DraftSnapshot sSwitch = makeDraftSnapshotForTest(
                6L, "k_alice", "uid_alice", 10L, "cid_sw", Collections.singletonMap("q0", "A"), true);
        EveTestPlayerFragment.DraftWriteResult switchRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, sSwitch, true, () -> false, lastSeq,
                (slot, owner, gen) -> "uid_bob".equals(owner), 1);
        assertFalse(switchRes.ok);
        assertTrue(switchRes.staleOrCleared);
        assertEquals("", realPrefs.getString("k_alice", ""));

        // Stale writeSeq (< lastCommittedSeq) ignored -> never overwrites newer state
        EveTestPlayerFragment.DraftSnapshot sStale = makeDraftSnapshotForTest(
                4L, "k_alice", "uid_alice", 10L, "cid_sw", Collections.singletonMap("q0", "B"), true);
        EveTestPlayerFragment.DraftWriteResult staleRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, sStale, true, () -> false, lastSeq, (s, o, g) -> true, 1);
        assertFalse(staleRes.ok);
        assertTrue(staleRes.staleOrCleared);
        assertEquals("", realPrefs.getString("k_alice", ""));

        // 13: Successful submission cleared draft -> late queued write CANNOT resurrect cleared draft
        EveTestPlayerFragment.DraftSnapshot sLate = makeDraftSnapshotForTest(
                10L, "k_alice", "uid_alice", 10L, "cid_sw", Collections.singletonMap("q0", "C"), true);
        EveTestPlayerFragment.DraftWriteResult clearedRes = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                ctrlCtx, sLate, true, () -> true, lastSeq, (s, o, g) -> true, 1);
        assertFalse(clearedRes.ok);
        assertTrue(clearedRes.staleOrCleared);
        assertEquals("", realPrefs.getString("k_alice", ""));
    }

    @Test
    public void w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles() {
        // 7, 8: Twenty consecutive 750ms lifecycle intervals MUST consume EXACTLY 15,000ms (15s)
        EveTestPlayerFragment.SessionTimerState timer = new EveTestPlayerFragment.SessionTimerState();
        long now = 100_000L;
        timer.start(60, 60, now);
        long initialDeadline = timer.getDeadlineElapsedMs();
        assertEquals(160_000L, initialDeadline);

        for (int i = 0; i < 20; i++) {
            now += 750L; // pause/resume cycle with sub-second elapsed time
            assertEquals("deadline must never move on pause/resume", initialDeadline, timer.getDeadlineElapsedMs());
            assertFalse(timer.isExpired(now));
        }
        assertEquals(45_000L, timer.getRemainingMillis(now));
        assertEquals(45, timer.getRemainingSecondsForDisplay(now));
        assertEquals(45, timer.getConservativeRemainingSecondsForPersistence(now));

        // 9: Deadline reached during pause -> immediately expired on resume, freeze locks 0
        now = 160_000L;
        assertTrue(timer.isExpired(now));
        assertEquals(0, timer.getRemainingSecondsForDisplay(now));
        assertEquals(0, timer.freeze(true, now));
        assertTrue(timer.isExpired(now + 5_000L));

        // 10: Untimed exam remains untimed indefinitely
        EveTestPlayerFragment.SessionTimerState untimed = new EveTestPlayerFragment.SessionTimerState();
        untimed.start(0, 0, 10_000L);
        assertFalse(untimed.isExpired(999_999_999L));
        assertEquals(0L, untimed.getRemainingMillis(999_999_999L));

        // 11: Process restoration cannot increase remaining time (can only tighten)
        EveTestPlayerFragment.SessionTimerState restored = new EveTestPlayerFragment.SessionTimerState();
        restored.start(60, 30, 50_000L); // deadline = 80_000L
        restored.clampFromRestored(55, 50_000L); // larger restored value ignored!
        assertEquals(80_000L, restored.getDeadlineElapsedMs());
        restored.clampFromRestored(12, 50_000L); // smaller restored value tightens deadline!
        assertEquals(62_000L, restored.getDeadlineElapsedMs());
    }

    // ========================================================================
    // W2.4A — Authoritative Pre-Exam Instructions & Launch Sheet Regressions
    // ========================================================================

    @Test
    public void w24a_parseGeneratedTestsAndLaunchSpecHonorOverridesFractionalUntimedAndLegacy() throws Exception {
        // Parent exam: OMR=true, wrong=1/3, blank=1/3, mpq=2, dq=15, extra=10, 60 min
        EveExamModels.ExamSummary parentExam = makeExamSummaryWithRules("ex_w24a", true, "1/3", "1/3", 2.0, 15.0, 10);

        // 01, 02, 03, 05, 11, 14: Full Mock overriding parent with wrong=0, OMR=false, untimed (0/0)
        JSONObject overrideTest = new JSONObject()
                .put("id", "gt_override")
                .put("examId", "ex_w24a")
                .put("examName", "RAS Pre")
                .put("title", "No Negative Mock")
                .put("status", "live")
                .put("testKind", "full")
                .put("questionCount", 10)
                .put("timeLimitMinutes", 0)
                .put("baseTimeLimitMinutes", 0)
                .put("extraMinutesForE", 0)
                .put("effectiveTimeLimitMinutes", 0)
                .put("effectiveTimeLimitSeconds", 0)
                .put("omrFifthOptionEnabled", false)
                .put("markingRules", new JSONObject()
                        .put("questionCount", 10)
                        .put("totalMarks", 20)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1)
                        .put("wrongPenaltyNum", 0)
                        .put("wrongPenaltyDen", 1)
                        .put("wrongPenaltyText", "0")
                        .put("omrFifthOptionEnabled", false)
                        .put("extraMinutesForE", 0));

        // 04, 06, 07, 08, 15: Topic-Wise with 60+10=70 min (NEVER 80!), 2 marks/Q, 1/3 wrong (-2/3), 1/4 Option E (-1/2), 1/3 blank (-2/3), >10%
        JSONObject omrTopic = new JSONObject()
                .put("id", "gt_omr_topic")
                .put("examId", "ex_w24a")
                .put("examName", "RAS Pre")
                .put("title", "Polity Drill")
                .put("topicTitle", "Indian Polity")
                .put("status", "live")
                .put("testKind", "topic")
                .put("questionCount", 150)
                .put("timeLimitMinutes", 60)
                .put("baseTimeLimitMinutes", 60)
                .put("extraMinutesForE", 10)
                .put("effectiveTimeLimitMinutes", 70)
                .put("effectiveTimeLimitSeconds", 4200)
                .put("omrFifthOptionEnabled", true)
                .put("markingRules", new JSONObject()
                        .put("questionCount", 150)
                        .put("totalMarks", 300)
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 1)
                        .put("wrongPenaltyNum", 1)
                        .put("wrongPenaltyDen", 3)
                        .put("wrongPenaltyText", "1/3")
                        .put("omrFifthOptionEnabled", true)
                        .put("explicitEPenaltyNum", 1)
                        .put("explicitEPenaltyDen", 4)
                        .put("explicitEPenaltyText", "1/4")
                        .put("blankPenaltyNum", 1)
                        .put("blankPenaltyDen", 3)
                        .put("blankPenaltyText", "1/3")
                        .put("disqualifyBlankPct", 10)
                        .put("extraMinutesForE", 10));

        // 06 (exact reduced ratio from totalMarks/questionCount): 200/150 = 4/3 marks/Q, 1/3 ratio -> -4/9 mark
        JSONObject derivedMpqPyq = new JSONObject()
                .put("id", "gt_derived_pyq")
                .put("examId", "ex_w24a")
                .put("title", "PYQ 2024")
                .put("status", "live")
                .put("testKind", "pyq")
                .put("questionCount", 150)
                .put("timeLimitMinutes", 180)
                .put("markingRules", new JSONObject()
                        .put("questionCount", 150)
                        .put("totalMarks", 200)
                        .put("wrongPenaltyNum", 1)
                        .put("wrongPenaltyDen", 3)
                        .put("wrongPenaltyText", "1/3")
                        .put("omrFifthOptionEnabled", false));

        // 09: Legacy test with missing effective* and missing markingRules
        JSONObject legacyTest = new JSONObject()
                .put("id", "gt_legacy")
                .put("examId", "ex_w24a")
                .put("title", "Legacy Mock")
                .put("status", "live")
                .put("testKind", "full")
                .put("questionCount", 50)
                .put("timeLimitMinutes", 45);

        // 10: Malformed markingRules (den = 0) & non-boolean top-level omrFifthOptionEnabled
        JSONObject malformedTest = new JSONObject()
                .put("id", "gt_malformed")
                .put("examId", "ex_w24a")
                .put("title", "Broken Mock")
                .put("status", "live")
                .put("testKind", "full")
                .put("questionCount", 25)
                .put("omrFifthOptionEnabled", "yes")
                .put("markingRules", new JSONObject()
                        .put("marksPerQuestionNum", 2)
                        .put("marksPerQuestionDen", 0)
                        .put("wrongPenaltyNum", 1)
                        .put("wrongPenaltyDen", 3));

        JSONArray payload = new JSONArray()
                .put(overrideTest)
                .put(omrTopic)
                .put(derivedMpqPyq)
                .put(legacyTest)
                .put(malformedTest);

        // 12: Both online parse and cached raw-JSON re-parse via parseGeneratedTests produce identical models
        List<EveExamModels.GeneratedTestSummary> parsed = EveExamRepository.parseGeneratedTests(payload);
        List<EveExamModels.GeneratedTestSummary> reParsed = EveExamRepository.parseGeneratedTests(new JSONArray(payload.toString()));
        assertEquals(5, parsed.size());
        assertEquals(5, reParsed.size());

        // Override Full Mock assertions
        EveExamTestsFragment.LaunchDialogSpec s0 = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(0), null, null, false, false, null);
        assertEquals("10", s0.questionsText);
        assertEquals("20", s0.maxMarksText);
        assertEquals("Untimed", s0.durationText);
        assertEquals("+2 / 0", s0.markingShortText);
        assertTrue(s0.wrongRuleDetailText.contains("None (0)"));
        assertFalse("Explicit OMR false must hide OMR disclosure", s0.omrEnabled);
        assertEquals("", s0.omrExplanationText);
        assertFalse("Full Mock must never expose Tutor Mode", s0.allowTutorMode);
        assertEquals("Start Test", s0.primaryActionLabel);
        assertEquals("Not downloaded for offline", s0.offlineStatusText);

        // OMR Topic-Wise assertions (60+10=70 once, exact -2/3, -1/2 Option E, >10% strict)
        EveExamTestsFragment.LaunchDialogSpec s1 = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(1), null, null, true, false, null);
        EveExamTestsFragment.LaunchDialogSpec s1Cached = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, reParsed.get(1), null, null, true, false, null);
        assertEquals(s1.compactMetadata, s1Cached.compactMetadata);
        assertEquals("70 min", s1.durationText);
        assertEquals("60 min + 10 min Option E", s1.durationDetailText);
        assertEquals("300", s1.maxMarksText);
        assertEquals("+2 / -2/3", s1.markingShortText);
        assertTrue("Must distinguish 1/3 ratio from -2/3 absolute marks", s1.wrongRuleDetailText.contains("-2/3 mark (1/3 ratio)"));
        assertTrue(s1.omrEnabled);
        assertEquals("-1/2 mark (1/4 ratio)", s1.omrOptionEPenaltyText);
        assertEquals("-2/3 mark (1/3 ratio)", s1.omrBlankPenaltyText);
        assertEquals(">10% completely blank disqualifies", s1.omrDisqualificationText);
        assertTrue(s1.omrExplanationText.contains("different from Option E"));
        assertTrue("Topic-Wise must expose eligible Tutor Mode", s1.allowTutorMode);
        assertEquals("Available offline", s1.offlineStatusText);
        assertEquals("Remove Offline Copy", s1.offlineActionLabel);

        // Derived rational PYQ assertions (200/150 = 4/3, 1/3 ratio = -4/9)
        EveExamTestsFragment.LaunchDialogSpec s2 = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(2), null, null, false, true, null);
        assertEquals("+4/3 / -4/9", s2.markingShortText);
        assertTrue(s2.wrongRuleDetailText.contains("-4/9 mark (1/3 ratio)"));
        assertFalse(s2.omrEnabled);
        assertTrue("PYQ must expose eligible Tutor Mode", s2.allowTutorMode);
        assertEquals("Downloading for offline\u2026", s2.offlineStatusText);

        // Legacy compatibility assertions
        EveExamTestsFragment.LaunchDialogSpec s3 = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(3), null, null, false, false, "Network timeout");
        assertEquals("50", s3.questionsText);
        assertEquals("45 min", s3.durationText);
        assertTrue(s3.omrEnabled);
        assertEquals("Download failed: Network timeout", s3.offlineStatusText);
        assertEquals("Retry Offline Download", s3.offlineActionLabel);

        // Malformed metadata MUST NOT silently fall back to permissive defaults
        EveExamTestsFragment.LaunchDialogSpec s4 = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(4), null, null, false, false, null);
        assertTrue(s4.rulesUnavailable);
        assertEquals("Unavailable", s4.maxMarksText);
        assertEquals("Unavailable", s4.durationText);
        assertEquals("Unavailable", s4.markingShortText);
        assertFalse(s4.omrEnabled);
        assertTrue(s4.rulesWarningText.startsWith("Warning:"));

        // 13: Active session -> Resume + frozen-rule caveat; Past non-ranked (counted=0) -> Restart without claiming tutor-assisted
        EveExamModels.AttemptSessionSummary activeSess = new EveExamModels.AttemptSessionSummary(
                "ex_w24a__gt_omr_topic", "PAUSED", 1000L, 4200, 120, 2000L, "cid_1", false);
        EveExamTestsFragment.LaunchDialogSpec resumeSpec = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(1), activeSess, null, true, false, null);
        assertEquals("Resume", resumeSpec.primaryActionLabel);
        assertEquals("Attempt in progress", resumeSpec.statusLabel);
        assertTrue(resumeSpec.activeSessionNote.contains("frozen"));

        EveExamModels.AttemptResult extraPast = new EveExamModels.AttemptResult(
                "att_extra", "ex_w24a__gt_override", "RAS Pre", "General", "Student",
                2.0, 10, 1, 0, 9, 1000L, 60, 0, Collections.emptyList());
        EveExamTestsFragment.LaunchDialogSpec restartSpec = EveExamTestsFragment.buildLaunchDialogSpec(
                parentExam, parsed.get(0), null, extraPast, false, false, null);
        assertEquals("Restart", restartSpec.primaryActionLabel);
        assertEquals("Completed earlier \u2022 Non-ranked", restartSpec.statusLabel);
        assertFalse("Must not label ordinary counted=0 attempt as tutor-assisted",
                restartSpec.statusLabel.toLowerCase(java.util.Locale.US).contains("tutor"));

        // 16 & 17: buildLaunchDialogMetadata delegates directly & missing exam never invents 20 Qs / 30 Min
        EveExamModels.GeneratedTestSummary bare = new EveExamModels.GeneratedTestSummary(
                "gt_bare", "ex_missing", "", "", "Bare Test", 0L, "live", 0, 0L);
        assertEquals(
                EveExamTestsFragment.buildLaunchDialogSpec(null, bare, null, null, false, false, null).compactMetadata,
                EveExamTestsFragment.buildLaunchDialogMetadata(null, bare));
        assertTrue(EveExamTestsFragment.buildLaunchDialogMetadata(null, bare).contains("Questions unavailable"));
        assertTrue(EveExamTestsFragment.buildLaunchDialogMetadata(null, bare).contains("Duration unavailable"));
        assertTrue(EveExamTestsFragment.buildLaunchDialogMetadata(null, bare).contains("Marking unavailable"));
    }

    // ========================================================================
    // W2.4B — Smart Submit Summary, Exact OMR Thresholds & Review Integrity
    // ========================================================================

    private static List<EveExamModels.TestQuestion> makeQuestions(int count) {
        List<EveExamModels.TestQuestion> list = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(new EveExamModels.TestQuestion(
                    "wq_" + i, "ex_w24b", i + 1, "Q" + i, "",
                    "A", "B", "C", "D",
                    "", "", "", "",
                    "Sec" + (i % 2)));
        }
        return list;
    }

    @Test
    public void w24b_submitReviewSummaryCountsOverlapStaleInvalidAndOmrThresholds() {
        // 01. All answered A–D
        List<EveExamModels.TestQuestion> qs4 = makeQuestions(4);
        java.util.Map<String, String> allAD = new java.util.HashMap<>();
        java.util.Set<String> allVis = new java.util.HashSet<>();
        for (int i = 0; i < 4; i++) {
            allAD.put("wq_" + i, "A");
            allVis.add("wq_" + i);
        }
        EveTestPlayerFragment.SubmitReviewSummary sAll = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs4, allAD, Collections.emptySet(), allVis, false, 10.0, "0", "0");
        assertEquals(4, sAll.totalQuestions);
        assertEquals(4, sAll.answeredADCount);
        assertEquals(0, sAll.explicitECount);
        assertEquals(0, sAll.completelyBlankCount);
        assertEquals(0, sAll.notVisitedCount);
        assertEquals(-1, sAll.firstBlankGlobalIdx);
        assertEquals(sAll.totalQuestions, sAll.answeredADCount + sAll.explicitECount + sAll.completelyBlankCount);
        assertEquals("", sAll.omrWarningText);

        // 02. All completely blank (never visited)
        EveTestPlayerFragment.SubmitReviewSummary sBlank = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs4, Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(), true, 10.0, "1/3", "0");
        assertEquals(4, sBlank.completelyBlankCount);
        assertEquals(4, sBlank.notVisitedCount);
        assertEquals(0, sBlank.firstBlankGlobalIdx);
        assertEquals(0, sBlank.firstNotVisitedGlobalIdx);
        assertTrue(sBlank.blankDisqualificationExceeded);
        assertEquals(sBlank.totalQuestions, sBlank.answeredADCount + sBlank.explicitECount + sBlank.completelyBlankCount);

        // 03. All explicitly E
        java.util.Map<String, String> allE = new java.util.HashMap<>();
        for (int i = 0; i < 4; i++) allE.put("wq_" + i, "E");
        EveTestPlayerFragment.SubmitReviewSummary sE = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs4, allE, Collections.emptySet(), allVis, true, 10.0, "1/3", "1/4");
        assertEquals(4, sE.explicitECount);
        assertEquals(0, sE.answeredADCount);
        assertEquals(0, sE.completelyBlankCount);
        assertEquals(0, sE.firstExplicitEGlobalIdx);
        assertFalse(sE.blankDisqualificationExceeded);
        assertTrue(sE.omrWarningText.contains("1/4"));
        assertFalse("Must never advise Option E as safe when E has non-zero penalty",
                sE.omrWarningText.toLowerCase(java.util.Locale.US).contains("safe"));

        // 04–10. Mixed A–D, E, blank, invalid, stale IDs, overlapping review marks & not-visited
        List<EveExamModels.TestQuestion> qs6 = makeQuestions(6);
        java.util.Map<String, String> mixed = new java.util.HashMap<>();
        mixed.put("wq_0", "B");
        mixed.put("wq_1", "C");
        mixed.put("wq_2", "E");
        mixed.put("wq_3", " ");
        mixed.put("wq_5", "Z"); // invalid selection preserved as blank + flagged
        mixed.put("stale_foreign_id", "A"); // must be ignored!
        java.util.Set<String> marked = new java.util.HashSet<>(java.util.Arrays.asList("wq_1", "wq_2", "wq_4", "stale_mark_id"));
        java.util.Set<String> visited = new java.util.HashSet<>(java.util.Arrays.asList("wq_0", "wq_1", "wq_2", "wq_3", "stale_vis_id"));

        EveTestPlayerFragment.SubmitReviewSummary sMix = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs6, mixed, marked, visited, true, 10.0, "1/3", "1/5");
        assertEquals(6, sMix.totalQuestions);
        assertEquals(2, sMix.answeredADCount);
        assertEquals(1, sMix.explicitECount);
        assertEquals(3, sMix.completelyBlankCount); // wq_3, wq_4, wq_5
        assertEquals(6, sMix.answeredADCount + sMix.explicitECount + sMix.completelyBlankCount);
        assertEquals(3, sMix.markedForReviewCount); // wq_1, wq_2, wq_4
        assertEquals(1, sMix.answeredADAndMarkedCount); // wq_1
        assertEquals(1, sMix.explicitEAndMarkedCount); // wq_2
        assertEquals(1, sMix.completelyBlankAndMarkedCount); // wq_4
        assertEquals(2, sMix.notVisitedCount); // wq_4, wq_5
        assertEquals(1, sMix.invalidSelectionCount); // wq_5
        assertEquals(3, sMix.firstBlankGlobalIdx);
        assertEquals(1, sMix.firstMarkedGlobalIdx);
        assertEquals(2, sMix.firstExplicitEGlobalIdx);
        assertEquals(4, sMix.firstNotVisitedGlobalIdx);
        // Verify original map untouched (invalid selection not dropped)
        assertEquals("Z", mixed.get("wq_5"));

        // 13 & 14. Exact scaled-integer OMR threshold & fractional boundary (strict >)
        assertFalse(EveTestPlayerFragment.isOmrBlankDisqualificationExceeded(true, 100, 10, 10.0));
        assertTrue(EveTestPlayerFragment.isOmrBlankDisqualificationExceeded(true, 100, 11, 10.0));
        assertFalse(EveTestPlayerFragment.isOmrBlankDisqualificationExceeded(true, 1000, 105, 10.5));
        assertTrue(EveTestPlayerFragment.isOmrBlankDisqualificationExceeded(true, 1000, 106, 10.5));
        assertFalse("OMR disabled must never trigger blank disqualification",
                EveTestPlayerFragment.isOmrBlankDisqualificationExceeded(false, 10, 10, 10.0));

        // Fractional threshold displayed without rounding down to 0 decimals
        String fracWarn = EveTestPlayerFragment.buildOmrSubmitWarningText(true, 1000, 106, 0, 10.5, "1/3", "0");
        assertTrue("Must display fractional threshold 10.5%", fracWarn.contains(">10.5% limit"));
        assertTrue("Must display 10.6%", fracWarn.contains("10.6%"));
        assertFalse("Must never say 'mark Option E to skip safely'",
                fracWarn.toLowerCase(java.util.Locale.US).contains("skip safely"));

        // 25. 500-question paper summary satisfies invariant in linear pass
        List<EveExamModels.TestQuestion> qs500 = makeQuestions(500);
        java.util.Map<String, String> ans500 = new java.util.HashMap<>();
        java.util.Set<String> vis500 = new java.util.HashSet<>();
        java.util.Set<String> mark500 = new java.util.HashSet<>();
        for (int i = 0; i < 500; i++) {
            if (i < 250) {
                ans500.put("wq_" + i, "A");
                vis500.add("wq_" + i);
            } else if (i < 350) {
                ans500.put("wq_" + i, "E");
                vis500.add("wq_" + i);
            }
            if (i % 10 == 0) mark500.add("wq_" + i);
        }
        EveTestPlayerFragment.SubmitReviewSummary s500 = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs500, ans500, mark500, vis500, true, 10.0, "1/3", "0");
        assertEquals(250, s500.answeredADCount);
        assertEquals(100, s500.explicitECount);
        assertEquals(150, s500.completelyBlankCount);
        assertEquals(50, s500.markedForReviewCount);
        assertEquals(150, s500.notVisitedCount);
        assertEquals(500, s500.answeredADCount + s500.explicitECount + s500.completelyBlankCount);
        assertTrue(s500.blankDisqualificationExceeded);
    }

    // ========================================================================
    // W2.5A — Shared Question State, Filters, Invalid Restored Drafts & Span
    // ========================================================================

    @Test
    public void w25a_sharedPaletteClassificationFiltersParityAndInvalidAnswers() {
        // 01. Single-question palette
        List<EveExamModels.TestQuestion> single = makeQuestions(1);
        List<EveTestPlayerFragment.PaletteItemState> singleStates =
                EveTestPlayerFragment.buildPaletteItemStates(
                        single, Collections.emptyMap(), Collections.emptySet(),
                        Collections.emptySet(), Collections.emptySet(), 0, false);
        assertEquals(1, singleStates.size());
        assertEquals(EveTestPlayerFragment.QuestionPrimaryBucket.BLANK, singleStates.get(0).primaryBucket);
        assertTrue(singleStates.get(0).current);
        assertFalse(singleStates.get(0).visited);
        assertEquals("Question 1, not visited, current question", singleStates.get(0).buildContentDescription());

        // 02–12. Mixed paper: A–D, explicit E, blank, answered+marked, E+marked, bookmarked, invalid, stale
        List<EveExamModels.TestQuestion> qs8 = makeQuestions(8);
        java.util.Map<String, String> ans = new java.util.HashMap<>();
        ans.put("wq_0", "A"); // answered
        ans.put("wq_1", "B"); // answered + marked + bookmarked
        ans.put("wq_2", "E"); // explicit E + current
        ans.put("wq_3", "E"); // explicit E + marked
        ans.put("wq_4", " "); // visited blank
        ans.put("wq_6", "Z"); // invalid restored selection + bookmarked (counted in blank bucket + invalid flag)
        ans.put("stale_id", "X"); // must be ignored in paper-scoped checks
        java.util.Set<String> marked = new java.util.HashSet<>(java.util.Arrays.asList("wq_1", "wq_3", "wq_5"));
        java.util.Set<String> visited = new java.util.HashSet<>(java.util.Arrays.asList("wq_0", "wq_1", "wq_2", "wq_3", "wq_4"));
        java.util.Set<String> bookmarked = new java.util.HashSet<>(java.util.Arrays.asList("wq_1", "wq_6", "stale_bm"));

        List<EveTestPlayerFragment.PaletteItemState> states =
                EveTestPlayerFragment.buildPaletteItemStates(qs8, ans, marked, visited, bookmarked, 2, true);
        EveTestPlayerFragment.SubmitReviewSummary summary =
                EveTestPlayerFragment.buildSubmitReviewSummary(qs8, ans, marked, visited, bookmarked, true, 10.0, "1/3", "0");

        // Primary invariant & W2.4B <-> W2.5A 100% parity across EVERY filter
        assertEquals(8, summary.answeredADCount + summary.explicitECount + summary.completelyBlankCount);
        for (EveTestPlayerFragment.PaletteFilter f : EveTestPlayerFragment.PaletteFilter.values()) {
            List<Integer> matched = EveTestPlayerFragment.filterPaletteIndices(states, f);
            assertEquals("Filter parity mismatch for " + f,
                    EveTestPlayerFragment.countForPaletteFilter(summary, f), matched.size());
        }

        // Exact membership & original global numbering
        assertEquals(java.util.Arrays.asList(0, 1, 2, 3, 4, 5, 6, 7),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.ALL));
        assertEquals(java.util.Arrays.asList(0, 1),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.ANSWERED_AD));
        assertEquals(java.util.Arrays.asList(4, 5, 6, 7),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.BLANK));
        assertEquals(java.util.Arrays.asList(1, 3, 5),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.MARKED));
        assertEquals(Collections.singletonList(1),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.ANSWERED_AND_MARKED));
        assertEquals(java.util.Arrays.asList(5, 6, 7),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.NOT_VISITED));
        assertEquals(java.util.Arrays.asList(2, 3),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.EXPLICIT_E));
        assertEquals(java.util.Arrays.asList(1, 6),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.BOOKMARKED));
        assertEquals(Collections.singletonList(6),
                EveTestPlayerFragment.filterPaletteIndices(states, EveTestPlayerFragment.PaletteFilter.INVALID));

        // Zero-result filter returns empty list honestly
        assertTrue(EveTestPlayerFragment.filterPaletteIndices(singleStates, EveTestPlayerFragment.PaletteFilter.BOOKMARKED).isEmpty());
        assertTrue(EveTestPlayerFragment.filterPaletteIndices(singleStates, EveTestPlayerFragment.PaletteFilter.INVALID).isEmpty());

        // Accessibility descriptions
        assertEquals("Question 2, answered, marked for review, bookmarked", states.get(1).buildContentDescription());
        assertEquals("Question 3, Option E selected, current question", states.get(2).buildContentDescription());
        assertEquals("Question 6, not visited, marked for review", states.get(5).buildContentDescription());
        assertEquals("Question 7, invalid saved selection, bookmarked", states.get(6).buildContentDescription());

        // Invalid Option E when OMR is disabled flags both incompatibleOptionE and invalidSelection
        List<EveTestPlayerFragment.PaletteItemState> omrOff =
                EveTestPlayerFragment.buildPaletteItemStates(qs8, ans, marked, visited, bookmarked, 2, false);
        assertTrue(omrOff.get(2).invalidSelection && omrOff.get(2).incompatibleOptionE);
        assertEquals("Question 3, invalid Option E saved, current question", omrOff.get(2).buildContentDescription());

        // Paper-scoped invalid detection ignores stale foreign IDs
        java.util.Set<String> allInvalid = EveTestPlayerFragment.findInvalidAnswerQuestionIds(ans, true);
        assertTrue(allInvalid.contains("wq_6") && allInvalid.contains("stale_id"));
        java.util.Set<String> paperInvalid = EveTestPlayerFragment.findPaperInvalidAnswerQuestionIds(qs8, ans, true);
        assertEquals(Collections.singleton("wq_6"), paperInvalid);

        // FinalizationSnapshot preserves original invalid selection and flags hasInvalidSelection
        EveTestPlayerFragment.FinalizationSnapshot snap = new EveTestPlayerFragment.FinalizationSnapshot(
                "ak_w25a", "cid_w25a", "Exam", "Cat", 0, "u1", 1L, 1000L, 0, true, true, true,
                qs8, ans, bookmarked, marked, Collections.emptyMap(), Collections.emptyMap(), Collections.emptySet());
        assertTrue(snap.hasInvalidSelection);
        assertFalse(snap.hasIncompatibleOptionE);
        assertEquals(Collections.singleton("wq_6"), snap.invalidSelectionIds);
        assertEquals("Z", snap.selectedAnswers.get("wq_6"));

        // Responsive column span calculation
        assertEquals(4, EveTestPlayerFragment.computePaletteSpanCount(200, 58));
        assertEquals(5, EveTestPlayerFragment.computePaletteSpanCount(0, 58));
        assertEquals(5, EveTestPlayerFragment.computePaletteSpanCount(312, 58));
        assertEquals(10, EveTestPlayerFragment.computePaletteSpanCount(900, 58));

        // 500-question mixed paper classification & filter order parity
        List<EveExamModels.TestQuestion> qs500 = makeQuestions(500);
        java.util.Map<String, String> ans500 = new java.util.HashMap<>();
        java.util.Set<String> vis500 = new java.util.HashSet<>();
        java.util.Set<String> mark500 = new java.util.HashSet<>();
        java.util.Set<String> bm500 = new java.util.HashSet<>();
        for (int i = 0; i < 500; i++) {
            if (i < 200) { ans500.put("wq_" + i, "C"); vis500.add("wq_" + i); }
            else if (i < 260) { ans500.put("wq_" + i, "E"); vis500.add("wq_" + i); }
            if (i % 25 == 0) mark500.add("wq_" + i);
            if (i % 50 == 0) bm500.add("wq_" + i);
        }
        List<EveTestPlayerFragment.PaletteItemState> st500 =
                EveTestPlayerFragment.buildPaletteItemStates(qs500, ans500, mark500, vis500, bm500, 449, true);
        EveTestPlayerFragment.SubmitReviewSummary sum500 =
                EveTestPlayerFragment.buildSubmitReviewSummary(qs500, ans500, mark500, vis500, bm500, true, 10.0, "1/3", "0");
        assertEquals(500, st500.size());
        assertEquals(Integer.valueOf(0), EveTestPlayerFragment.filterPaletteIndices(st500, EveTestPlayerFragment.PaletteFilter.ALL).get(0));
        assertEquals(Integer.valueOf(499), EveTestPlayerFragment.filterPaletteIndices(st500, EveTestPlayerFragment.PaletteFilter.ALL).get(499));
        for (EveTestPlayerFragment.PaletteFilter f : EveTestPlayerFragment.PaletteFilter.values()) {
            assertEquals(EveTestPlayerFragment.countForPaletteFilter(sum500, f),
                    EveTestPlayerFragment.filterPaletteIndices(st500, f).size());
        }
    }

    // ========================================================================
    // W2.5B — Smart Timer Visibility, Threshold Warnings, Elimination & A11y
    // ========================================================================

    @Test
    public void w25b_timerVisibilityAutoRevealAndDeadlinePreservation() {
        EveTestPlayerFragment.SessionTimerState session = new EveTestPlayerFragment.SessionTimerState();
        EveTestPlayerFragment.TimerUxState ux = new EveTestPlayerFragment.TimerUxState();

        // 01. New timed attempt starts visible and hideable above 5 minutes
        session.start(900, 900, 10_000L);
        ux.configure(900, 900);
        assertFalse(ux.isHidden());
        assertFalse(ux.isEffectivelyHidden(900));
        assertTrue(ux.canHideTimer(900));
        long expectedDeadline = session.getDeadlineElapsedMs();

        // 02. Hide and reveal never alter the authoritative monotonic deadline
        assertTrue(ux.toggleHidden(850));
        assertTrue(ux.isEffectivelyHidden(850));
        assertEquals(expectedDeadline, session.getDeadlineElapsedMs());
        assertFalse(ux.toggleHidden(820));
        assertFalse(ux.isEffectivelyHidden(820));
        assertEquals(expectedDeadline, session.getDeadlineElapsedMs());

        // 03. Hidden countdown auto-reveals at 300s and blocks re-hiding in final 5 minutes
        assertTrue(ux.toggleHidden(600));
        assertTrue(ux.isEffectivelyHidden(301));
        assertFalse(ux.applyAutoRevealIfNeeded(301));
        assertTrue(ux.applyAutoRevealIfNeeded(300));
        assertFalse(ux.isHidden());
        assertFalse(ux.isEffectivelyHidden(300));
        assertFalse(ux.canHideTimer(300));
        assertFalse(ux.toggleHidden(240));
        assertFalse(ux.isHidden());
        assertEquals(expectedDeadline, session.getDeadlineElapsedMs());

        // 10. Hidden countdown still expires normally at exact deadline and suppresses warnings
        EveTestPlayerFragment.SessionTimerState expSession = new EveTestPlayerFragment.SessionTimerState();
        EveTestPlayerFragment.TimerUxState expUx = new EveTestPlayerFragment.TimerUxState();
        expSession.start(600, 600, 5_000L);
        expUx.configure(600, 600);
        assertTrue(expUx.toggleHidden(600));
        assertTrue(expSession.isExpired(605_000L));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, expUx.evaluateTick(0, true));
        assertFalse(expUx.isHidden());
        assertTrue(expUx.isFiveMinWarningShown());
        assertTrue(expUx.isOneMinWarningShown());

        // 09. Untimed examination has no countdown controls or warnings
        EveTestPlayerFragment.TimerUxState untimed = new EveTestPlayerFragment.TimerUxState();
        untimed.configure(0, 0);
        assertFalse(untimed.canHideTimer(0));
        assertFalse(untimed.isEffectivelyHidden(0));
        assertFalse(untimed.toggleHidden(0));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, untimed.evaluateTick(0, false));

        // 11. Existing 120-second low-time visual warning semantics preserved
        assertFalse(EveTestPlayerFragment.isLowTimeWarning(121, 900));
        assertTrue(EveTestPlayerFragment.isLowTimeWarning(120, 900));
        assertTrue(EveTestPlayerFragment.isLowTimeWarning(1, 900));
        assertFalse(EveTestPlayerFragment.isLowTimeWarning(0, 0));
    }

    @Test
    public void w25b_timerWarningsDelayedTicksMultipleCrossingsAndShortExams() {
        // 04 & 05. Delayed tick crossing 300s fires 5-min once; crossing 60s fires 1-min once
        EveTestPlayerFragment.TimerUxState ux = new EveTestPlayerFragment.TimerUxState();
        ux.configure(1200, 1200);
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(305, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.FIVE_MINUTES, ux.evaluateTick(294, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(290, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(120, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(61, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.ONE_MINUTE, ux.evaluateTick(54, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(53, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(1, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, ux.evaluateTick(0, true));

        // 06. Multiple missed thresholds while backgrounded emit ONLY the most urgent warning (1 min)
        EveTestPlayerFragment.TimerUxState bgUx = new EveTestPlayerFragment.TimerUxState();
        bgUx.configure(1200, 1200);
        assertTrue(bgUx.toggleHidden(400));
        assertTrue(bgUx.applyAutoRevealIfNeeded(45));
        assertEquals(EveTestPlayerFragment.TimerWarning.ONE_MINUTE, bgUx.evaluateTick(45, false));
        assertTrue(bgUx.isFiveMinWarningShown());
        assertTrue(bgUx.isOneMinWarningShown());
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, bgUx.evaluateTick(44, false));
        assertFalse(bgUx.isHidden());

        // 07. Draft restoration / pause-resume never duplicates warnings or preserves hidden <= 300s
        EveTestPlayerFragment.TimerUxState restored = new EveTestPlayerFragment.TimerUxState();
        restored.configure(1200, 400);
        restored.restoreFromDraft(true, true, false, 400);
        assertTrue(restored.isEffectivelyHidden(400));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, restored.evaluateTick(280, false));
        assertFalse(restored.isHidden());
        assertEquals(EveTestPlayerFragment.TimerWarning.ONE_MINUTE, restored.evaluateTick(60, false));

        EveTestPlayerFragment.TimerUxState restoredLate = new EveTestPlayerFragment.TimerUxState();
        restoredLate.configure(1200, 290);
        restoredLate.restoreFromDraft(true, false, false, 290);
        assertFalse(restoredLate.isHidden());
        assertFalse(restoredLate.canHideTimer(290));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, restoredLate.evaluateTick(290, false));

        // 08. Short timed examinations stay visibly timed and suppress obsolete start alerts
        EveTestPlayerFragment.TimerUxState short5 = new EveTestPlayerFragment.TimerUxState();
        short5.configure(240, 240);
        assertFalse(short5.canHideTimer(240));
        assertTrue(short5.isFiveMinWarningShown());
        assertFalse(short5.isOneMinWarningShown());
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, short5.evaluateTick(240, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.ONE_MINUTE, short5.evaluateTick(60, false));

        EveTestPlayerFragment.TimerUxState short1 = new EveTestPlayerFragment.TimerUxState();
        short1.configure(60, 60);
        assertFalse(short1.canHideTimer(60));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, short1.evaluateTick(60, false));
        assertEquals(EveTestPlayerFragment.TimerWarning.NONE, short1.evaluateTick(30, false));
    }

    @Test
    public void w25b_eliminationStateIntegrityLegacyReconciliationAndReviewParity() {
        List<EveExamModels.TestQuestion> qs = makeQuestions(3);
        java.util.Set<String> validIds = new java.util.HashSet<>(java.util.Arrays.asList("wq_0", "wq_1", "wq_2"));
        java.util.Map<String, String> selected = new java.util.HashMap<>();
        java.util.Map<String, String> firstPicks = new java.util.HashMap<>();
        java.util.Map<String, java.util.Set<String>> eliminated = new java.util.HashMap<>();

        // 13. Reversible A-D elimination and restoration prunes empty sets
        assertEquals(EveTestPlayerFragment.EliminationOutcome.ELIMINATED,
                EveTestPlayerFragment.applyEliminationToggle("wq_0", "b", selected, eliminated, validIds));
        assertTrue(eliminated.get("wq_0").contains("B"));
        assertEquals(EveTestPlayerFragment.EliminationOutcome.RESTORED,
                EveTestPlayerFragment.applyEliminationToggle("wq_0", "B", selected, eliminated, validIds));
        assertNull(eliminated.get("wq_0"));

        // 16 & 21. Option E, unsupported letters, and stale question IDs rejected
        assertFalse(EveTestPlayerFragment.isEliminableOptionLetter("E"));
        assertFalse(EveTestPlayerFragment.isEliminableOptionLetter("F"));
        assertFalse(EveTestPlayerFragment.isEliminableOptionLetter(""));
        assertEquals(EveTestPlayerFragment.EliminationOutcome.IGNORED_OPTION_E,
                EveTestPlayerFragment.applyEliminationToggle("wq_0", "E", selected, eliminated, validIds));
        assertEquals(EveTestPlayerFragment.EliminationOutcome.IGNORED_INVALID,
                EveTestPlayerFragment.applyEliminationToggle("wq_0", "Z", selected, eliminated, validIds));
        assertEquals(EveTestPlayerFragment.EliminationOutcome.IGNORED_STALE_QUESTION,
                EveTestPlayerFragment.applyEliminationToggle("foreign_q", "A", selected, eliminated, validIds));

        // 14 & 17. Selected option cannot retain hidden elimination; firstPicks & selection preserved
        selected.put("wq_0", "A");
        firstPicks.put("wq_0", "A");
        eliminated.put("wq_0", new java.util.HashSet<>(java.util.Arrays.asList("A", "C", "E", "X")));
        assertEquals(EveTestPlayerFragment.EliminationOutcome.BLOCKED_SELECTED,
                EveTestPlayerFragment.applyEliminationToggle("wq_0", "A", selected, eliminated, validIds));
        assertEquals("A", selected.get("wq_0"));
        assertEquals("A", firstPicks.get("wq_0"));
        assertFalse(eliminated.get("wq_0").contains("A"));

        // Defensive legacy reconciliation cleans contradictory, invalid, and foreign entries without losing answers
        eliminated.put("wq_1", new java.util.HashSet<>(java.util.Arrays.asList("D", "E")));
        selected.put("wq_1", "D");
        eliminated.put("foreign_q", new java.util.HashSet<>(Collections.singletonList("B")));
        EveTestPlayerFragment.reconcileEliminatedOptions(selected, eliminated, validIds);
        assertEquals("A", selected.get("wq_0"));
        assertEquals("D", selected.get("wq_1"));
        assertEquals(Collections.singleton("C"), eliminated.get("wq_0"));
        assertNull(eliminated.get("wq_1"));
        assertNull(eliminated.get("foreign_q"));

        // 17 & 18. Elimination does not affect submit review counts or unanswered counts
        EveTestPlayerFragment.SubmitReviewSummary before = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs, selected, Collections.emptySet(), validIds, Collections.emptySet(), true, 10.0, "0", "0");
        assertEquals(EveTestPlayerFragment.EliminationOutcome.ELIMINATED,
                EveTestPlayerFragment.applyEliminationToggle("wq_2", "A", selected, eliminated, validIds));
        EveTestPlayerFragment.SubmitReviewSummary after = EveTestPlayerFragment.buildSubmitReviewSummary(
                qs, selected, Collections.emptySet(), validIds, Collections.emptySet(), true, 10.0, "0", "0");
        assertEquals(before.answeredADCount, after.answeredADCount);
        assertEquals(before.completelyBlankCount, after.completelyBlankCount);
        assertEquals(before.explicitECount, after.explicitECount);
        assertEquals(before.markedForReviewCount, after.markedForReviewCount);
        assertTrue(firstPicks.size() == 1 && "A".equals(firstPicks.get("wq_0")));
    }

    @Test
    public void w25b_draftPersistenceA11yLabelsAndWidgetRecycling() throws Exception {
        // 19. Draft persistence preserves timerHidden, warning flags, and valid elimination
        SharedPreferences prefs = appContext.getSharedPreferences("eve_test_drafts", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        java.util.Map<String, List<String>> elimMap = new java.util.HashMap<>();
        elimMap.put("wq_0", Collections.singletonList("B"));
        EveTestPlayerFragment.DraftSnapshot snap = new EveTestPlayerFragment.DraftSnapshot(
                1L, "k_w25b", "uid_w25b", 0, 1L, "cid_w25b", 0, 0, 1200, 700,
                1000L, 2000L, 3000L, false, false, "IN_PROGRESS", false,
                Collections.singletonMap("wq_0", "A"),
                Collections.emptyList(), Collections.emptyList(), Collections.singletonList("wq_0"),
                Collections.emptyMap(), Collections.singletonMap("wq_0", "A"),
                elimMap, true, true, false);
        EveTestPlayerFragment.DraftWriteResult wr = EveTestPlayerFragment.commitDraftSnapshotToStorage(
                appContext, snap, true, () -> false,
                new java.util.concurrent.atomic.AtomicLong(0L), (s, o, g) -> true, 1);
        assertTrue(wr.ok);
        JSONObject saved = new JSONObject(prefs.getString("k_w25b", "{}"));
        assertTrue(saved.getBoolean("timerHidden"));
        assertTrue(saved.getBoolean("timerWarn5"));
        assertFalse(saved.getBoolean("timerWarn1"));
        assertEquals("B", saved.getJSONObject("eliminated").getJSONArray("wq_0").getString(0));

        // Bilingual accessibility descriptions & action labels (never expose answers/keys)
        assertEquals("Eliminate option B",
                EveTestPlayerFragment.buildOptionActionLabel("B", false, false, false, false));
        assertEquals("Restore option B",
                EveTestPlayerFragment.buildOptionActionLabel("B", false, true, false, false));
        assertEquals("", EveTestPlayerFragment.buildOptionActionLabel("A", true, false, false, false));
        assertEquals("", EveTestPlayerFragment.buildOptionActionLabel("E", false, false, true, false));
        assertTrue(EveTestPlayerFragment.buildOptionAccessibilityDescription(
                "E", "Not attempted", false, false, true, false).contains("Available, not selected"));
        assertTrue(EveTestPlayerFragment.buildOptionAccessibilityDescription(
                "B", "Choice B", false, true, false, false).toLowerCase(java.util.Locale.US).contains("restore"));
        assertTrue(EveTestPlayerFragment.buildOptionStateDescription(false, true, false, true).contains("\u0939\u091f\u093e\u092f\u093e"));
        assertTrue(EveTestPlayerFragment.buildTimerAccessibilityDescription(400, true, true, false).toLowerCase(java.util.Locale.US).contains("hidden"));
        assertTrue(EveTestPlayerFragment.buildTimerAccessibilityDescription(400, false, true, false).contains("06:40"));
        assertTrue(EveTestPlayerFragment.buildTimerAccessibilityDescription(240, false, false, false).contains("5 minutes"));

        // 12, 15, 20, 21, 22. Real widget/View accessibility binding, recycling reset, expiry & active dialog timers
        EveTestPlayerFragment frag = new EveTestPlayerFragment(null, null, false);
        java.lang.reflect.Field allQField = EveTestPlayerFragment.class.getDeclaredField("allQuestions");
        allQField.setAccessible(true);
        List<EveExamModels.TestQuestion> qs = makeQuestions(2);
        allQField.set(frag, qs);
        java.lang.reflect.Field filtField = EveTestPlayerFragment.class.getDeclaredField("filteredIndices");
        filtField.setAccessible(true);
        filtField.set(frag, java.util.Arrays.asList(0, 1));
        java.lang.reflect.Field omrField = EveTestPlayerFragment.class.getDeclaredField("omrFifthOptionEnabled");
        omrField.setAccessible(true);
        omrField.setBoolean(frag, true);
        java.lang.reflect.Field slotField = EveTestPlayerFragment.class.getDeclaredField("capturedAccountSlot");
        slotField.setAccessible(true);
        slotField.setInt(frag, 0);
        java.lang.reflect.Field ownerField = EveTestPlayerFragment.class.getDeclaredField("capturedOwnerUid");
        ownerField.setAccessible(true);
        ownerField.set(frag, "uid_w25b");
        java.lang.reflect.Field selField = EveTestPlayerFragment.class.getDeclaredField("selectedAnswers");
        selField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, String> selMap = (java.util.Map<String, String>) selField.get(frag);
        selMap.put("wq_0", "A");
        java.lang.reflect.Field elimField = EveTestPlayerFragment.class.getDeclaredField("eliminatedOptions");
        elimField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, java.util.Set<String>> elimSetMap = (java.util.Map<String, java.util.Set<String>>) elimField.get(frag);
        elimSetMap.put("wq_0", new java.util.HashSet<>(Collections.singletonList("B")));

        // Verify hidden header pill keeps palette & submit review timers visible and updated
        java.lang.reflect.Field tlField = EveTestPlayerFragment.class.getDeclaredField("timeLimitSeconds");
        tlField.setAccessible(true);
        tlField.setInt(frag, 900);
        java.lang.reflect.Field uxField = EveTestPlayerFragment.class.getDeclaredField("timerUxState");
        uxField.setAccessible(true);
        EveTestPlayerFragment.TimerUxState ux = (EveTestPlayerFragment.TimerUxState) uxField.get(frag);
        ux.configure(900, 900);
        ux.toggleHidden(600);
        android.widget.LinearLayout timerContainer = new android.widget.LinearLayout(appContext);
        android.widget.TextView readout = new android.widget.TextView(appContext);
        android.widget.TextView palTimer = new android.widget.TextView(appContext);
        android.widget.TextView subTimer = new android.widget.TextView(appContext);
        java.lang.reflect.Field ctvField = EveTestPlayerFragment.class.getDeclaredField("circularTimerView");
        ctvField.setAccessible(true);
        Class<?> ctvClass = ctvField.getType();
        java.lang.reflect.Constructor<?> ctvCtor = ctvClass.getDeclaredConstructor(Context.class, org.telegram.ui.ActionBar.Theme.ResourcesProvider.class);
        ctvCtor.setAccessible(true);
        Object ctv = ctvCtor.newInstance(appContext, null);
        java.lang.reflect.Field tcField = EveTestPlayerFragment.class.getDeclaredField("timerContainer");
        tcField.setAccessible(true);
        tcField.set(frag, timerContainer);
        java.lang.reflect.Field trField = EveTestPlayerFragment.class.getDeclaredField("timerReadoutView");
        trField.setAccessible(true);
        trField.set(frag, readout);
        ctvField.set(frag, ctv);
        java.lang.reflect.Field aptField = EveTestPlayerFragment.class.getDeclaredField("activePaletteTimerView");
        aptField.setAccessible(true);
        aptField.set(frag, palTimer);
        java.lang.reflect.Field astField = EveTestPlayerFragment.class.getDeclaredField("activeSubmitTimerView");
        astField.setAccessible(true);
        astField.set(frag, subTimer);
        java.lang.reflect.Method updTimer = EveTestPlayerFragment.class.getDeclaredMethod("updateTimerPill", int.class);
        updTimer.setAccessible(true);
        updTimer.invoke(frag, 600);
        assertEquals(android.view.View.GONE, ((android.view.View) ctv).getVisibility());
        assertTrue(palTimer.getText().toString().contains("10:00"));
        assertTrue(subTimer.getText().toString().contains("10:00"));

        // Verify actual QuestionPagerAdapter.PageHolder accessibility actions & recycling reset
        Class<?> adapterClass = Class.forName("org.telegram.ui.eve.exams.EveTestPlayerFragment$QuestionPagerAdapter");
        java.lang.reflect.Constructor<?> adapterCtor = adapterClass.getDeclaredConstructor(EveTestPlayerFragment.class);
        adapterCtor.setAccessible(true);
        Object adapter = adapterCtor.newInstance(frag);
        android.widget.FrameLayout parent = new android.widget.FrameLayout(appContext);
        java.lang.reflect.Method createVh = adapterClass.getDeclaredMethod("onCreateViewHolder", android.view.ViewGroup.class, int.class);
        createVh.setAccessible(true);
        Object holder = createVh.invoke(adapter, parent, 0);
        Class<?> holderClass = holder.getClass();
        java.lang.reflect.Method bind = holderClass.getDeclaredMethod("bind", int.class, boolean.class);
        bind.setAccessible(true);
        bind.invoke(holder, 0, true);

        java.lang.reflect.Field tilesField = holderClass.getDeclaredField("optionTiles");
        tilesField.setAccessible(true);
        android.widget.LinearLayout[] tiles = (android.widget.LinearLayout[]) tilesField.get(holder);

        // Option A (selected): checked=true, NO eliminate action
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat infoA =
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.obtain();
        androidx.core.view.ViewCompat.onInitializeAccessibilityNodeInfo(tiles[0], infoA);
        assertTrue(infoA.isChecked());
        assertEquals("Selected", infoA.getStateDescription());
        assertFalse(hasActionWithLabel(infoA, "Eliminate option A"));

        // Option B (eliminated): checked=false, state=Eliminated, Restore action present
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat infoB =
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.obtain();
        androidx.core.view.ViewCompat.onInitializeAccessibilityNodeInfo(tiles[1], infoB);
        assertFalse(infoB.isChecked());
        assertEquals("Eliminated", infoB.getStateDescription());
        assertTrue(hasActionWithLabel(infoB, "Restore option B"));

        // Option E: Available, NO eliminate/restore action
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat infoE =
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.obtain();
        androidx.core.view.ViewCompat.onInitializeAccessibilityNodeInfo(tiles[4], infoE);
        assertTrue(String.valueOf(infoE.getStateDescription()).contains("Available"));
        assertFalse(hasActionWithLabel(infoE, "Eliminate option E"));

        // Stale/destroyed guard rejects performAccessibilityAction cleanly
        java.lang.reflect.Field a11yIdField = EveTestPlayerFragment.class.getDeclaredField("A11Y_ACTION_TOGGLE_ELIMINATE");
        a11yIdField.setAccessible(true);
        int elimActionId = a11yIdField.getInt(null);
        assertFalse(androidx.core.view.ViewCompat.performAccessibilityAction(tiles[1], elimActionId, null));

        // 20. Recycled holder clears obsolete accessibility descriptions & state
        java.lang.reflect.Method recycle = adapterClass.getDeclaredMethod("onViewRecycled", holderClass);
        recycle.setAccessible(true);
        recycle.invoke(adapter, holder);
        assertNull(tiles[0].getContentDescription());
        assertNull(androidx.core.view.ViewCompat.getStateDescription(tiles[1]));
        assertEquals(1.0f, tiles[1].getAlpha(), 0.001f);

        // 15. Rebinding Q2 (unselected, no eliminations) carries zero leftover state from Q1
        bind.invoke(holder, 1, true);
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat infoA2 =
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.obtain();
        androidx.core.view.ViewCompat.onInitializeAccessibilityNodeInfo(tiles[0], infoA2);
        assertFalse(infoA2.isChecked());
        assertEquals("Not selected", infoA2.getStateDescription());
        assertTrue(hasActionWithLabel(infoA2, "Eliminate option A"));

        // 22. Expiry freezes timer and blocks subsequent elimination (no leaked background writes)
        slotField.setInt(frag, -1);
        ownerField.set(frag, "");
        java.lang.reflect.Field stField = EveTestPlayerFragment.class.getDeclaredField("sessionTimer");
        stField.setAccessible(true);
        EveTestPlayerFragment.SessionTimerState st = (EveTestPlayerFragment.SessionTimerState) stField.get(frag);
        st.start(60, 0, android.os.SystemClock.elapsedRealtime());
        java.lang.reflect.Method toggleElim = EveTestPlayerFragment.class.getDeclaredMethod(
                "toggleEliminateOption", String.class, String.class, android.view.View.class);
        toggleElim.setAccessible(true);
        toggleElim.invoke(frag, "wq_1", "C", tiles[2]);
        assertNull(elimSetMap.get("wq_1"));
        java.lang.reflect.Field fcField = EveTestPlayerFragment.class.getDeclaredField("finalizationCoordinator");
        fcField.setAccessible(true);
        EveTestPlayerFragment.FinalizationCoordinator fc =
                (EveTestPlayerFragment.FinalizationCoordinator) fcField.get(frag);
        assertTrue(fc.isFinalized());
    }

    private static boolean hasActionWithLabel(
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat info, String expectedLabel) {
        for (androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat a : info.getActionList()) {
            CharSequence l = a.getLabel();
            if (l != null && expectedLabel.equals(l.toString())) {
                return true;
            }
        }
        return false;
    }
}
