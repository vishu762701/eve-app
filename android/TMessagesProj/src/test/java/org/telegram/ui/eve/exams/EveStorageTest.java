package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * JVM unit tests verifying {@link EveStorage} ({@code eve_cache4.db}) schema,
 * atomic transactions, answer secrecy stripping, account scoping, and
 * {@link EveExamRepository} delta sync via {@code GET /api/sync}.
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
public class EveStorageTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
    }

    @Test
    public void eveStorage_createsSchemaVersionedTables_stripsAnswerKeys_andSupportsAccountReset() throws Exception {
        File dbFile = new File(appContext.getCacheDir(), "unit_eve_cache4.db");
        if (dbFile.exists()) dbFile.delete();
        EveStorage storage = EveStorage.createIsolatedForTest(0, dbFile);
        try {
            assertEquals(EveStorage.SCHEMA_VERSION, storage.getSchemaVersion());
            assertTrue(storage.getDatabaseFile().exists());

            JSONArray examsArr = new JSONArray()
                    .put(new JSONObject()
                            .put("id", "ex-main")
                            .put("examName", "SSC CGL")
                            .put("category", "SSC")
                            .put("timeLimitMinutes", 60)
                            .put("questionCount", 100)
                            .put("publishMode", "live")
                            .put("generationPrompt", "SECRET_PROMPT")
                            .put("aiPrompt", "SECRET_AI_PROMPT"))
                    .put(new JSONObject()
                            .put("id", "ex-sub")
                            .put("examName", "SSC CGL Tier 2")
                            .put("parentExamId", "ex-main")
                            .put("category", "SSC")
                            .put("publishMode", "live"));

            JSONArray testsArr = new JSONArray()
                    .put(new JSONObject()
                            .put("id", "t-full-1")
                            .put("examId", "ex-main")
                            .put("examName", "SSC CGL")
                            .put("title", "Full Mock 1")
                            .put("status", "live")
                            .put("testKind", "full")
                            .put("questionCount", 100)
                            .put("generatedAt", 1000L)
                            .put("questions_json", "[{\"correctAnswer\":\"B\"}]")
                            .put("correctAnswer", "B"))
                    .put(new JSONObject()
                            .put("id", "t-topic-1")
                            .put("examId", "ex-main")
                            .put("title", "Polity Topic 1")
                            .put("status", "live")
                            .put("testKind", "topic")
                            .put("topicId", "top-polity")
                            .put("questionCount", 25)
                            .put("generatedAt", 2000L))
                    .put(new JSONObject()
                            .put("id", "t-pyq-1")
                            .put("examId", "ex-main")
                            .put("title", "2024 PYQ")
                            .put("status", "live")
                            .put("testKind", "pyq")
                            .put("questionCount", 50)
                            .put("generatedAt", 3000L));

            JSONArray pinsArr = new JSONArray().put("ex-main");
            JSONArray attemptsArr = new JSONArray().put(new JSONObject()
                    .put("id", "att-1")
                    .put("examId", "ex-main__t-full-1")
                    .put("examName", "SSC CGL")
                    .put("score", 85.5)
                    .put("total", 100)
                    .put("correct", 88)
                    .put("wrong", 10)
                    .put("unattempted", 2)
                    .put("timestamp", 4000L));
            JSONArray sessionsArr = new JSONArray().put(new JSONObject()
                    .put("examId", "ex-main__t-topic-1")
                    .put("status", "PAUSED")
                    .put("startedAt", 5000L)
                    .put("timeLimitSeconds", 1500)
                    .put("accumulatedActiveSeconds", 420)
                    .put("updatedAt", 5420L)
                    .put("clientAttemptId", "cid-topic-1"));

            storage.applySyncSnapshot(
                    "v2:abc123",
                    examsArr,
                    testsArr,
                    pinsArr,
                    attemptsArr,
                    sessionsArr,
                    new JSONArray().put(new JSONObject()
                            .put("id", "bc-1")
                            .put("title", "Notice")
                            .put("message", "Live mock out")
                            .put("sentAt", 6000L)
                            .put("isPinned", true)),
                    new JSONArray().put(new JSONObject()
                            .put("id", "poll-1")
                            .put("question", "Ready?")
                            .put("options", new JSONArray().put("Yes").put("No"))
                            .put("active", true)
                            .put("createdAt", 7000L)),
                    new JSONArray().put(new JSONObject()
                            .put("id", "bn-1")
                            .put("imageUrl", "https://eve.app/b.png")
                            .put("order", 1)
                            .put("active", true)),
                    new JSONArray().put(new JSONObject()
                            .put("questionId", "q-bm-1")
                            .put("examId", "ex-main")
                            .put("examName", "SSC CGL")
                            .put("questionText", "Saved Q")
                            .put("bookmarkedAt", 8000L)),
                    new JSONObject().put("announcementChannelName", "EVE Official"));
            assertEquals("v2:abc123", storage.getSyncVersion());
            assertTrue(storage.getLastSyncAtMs() > 0L);

            JSONArray loadedExams = storage.loadExamsJson();
            assertEquals(2, loadedExams.length());
            assertFalse(loadedExams.toString().contains("SECRET_PROMPT"));
            assertFalse(loadedExams.toString().contains("SECRET_AI_PROMPT"));

            JSONArray loadedTests = storage.loadTestsJson();
            assertEquals(3, loadedTests.length());
            assertFalse(loadedTests.toString().contains("questions_json"));
            assertFalse(loadedTests.toString().contains("correctAnswer"));

            List<EveExamModels.GeneratedTestSummary> examTests = storage.loadTestsForExam("ex-main");
            assertEquals(3, examTests.size());
            assertEquals("full", examTests.get(0).testKind);
            assertTrue(examTests.get(1).isTopicWise());
            assertTrue(examTests.get(2).isPyq());

            Set<String> pins = storage.loadPinnedExamIds();
            assertEquals(Collections.singleton("ex-main"), pins);

            List<EveExamModels.AttemptResult> attempts = storage.loadAttempts();
            assertEquals(1, attempts.size());
            assertEquals("att-1", attempts.get(0).attemptId);

            Map<String, EveExamModels.AttemptSessionSummary> sessions = storage.loadSessions();
            assertEquals(1, sessions.size());
            assertTrue(sessions.get("ex-main__t-topic-1").isPaused());

            assertEquals(1, storage.loadBroadcastsJson().length());
            assertEquals(1, storage.loadPollsJson().length());
            assertEquals(1, storage.loadBannersJson().length());
            assertEquals(1, storage.loadBookmarksJson().length());
            assertTrue(storage.loadKvCache(EveStorage.KV_APP_CONFIG).contains("EVE Official"));

            storage.saveKvCache(EveStorage.KV_LAST_SEEN_ANNOUNCEMENT_MS, "9000", true);
            storage.saveLeaderboardJson("overall", "{\"entries\":[],\"stats\":{\"participants\":5}}");
            assertTrue(storage.loadLeaderboardJson("overall").contains("participants"));

            // clearUserData preserves public exams/tests/banners/broadcasts/app_config while clearing user-scoped rows
            storage.clearUserData();
            assertEquals(2, storage.loadExamsJson().length());
            assertEquals(3, storage.loadTestsJson().length());
            assertEquals(1, storage.loadBannersJson().length());
            assertEquals(1, storage.loadBroadcastsJson().length());
            assertTrue(storage.loadKvCache(EveStorage.KV_APP_CONFIG).contains("EVE Official"));
            assertTrue(storage.loadPinnedExamIds().isEmpty());
            assertTrue(storage.loadAttempts().isEmpty());
            assertTrue(storage.loadSessions().isEmpty());
            assertEquals(0, storage.loadBookmarksJson().length());
            assertEquals(0, storage.loadPollsJson().length());
            assertEquals("", storage.loadKvCache(EveStorage.KV_LAST_SEEN_ANNOUNCEMENT_MS));
            assertEquals("", storage.loadLeaderboardJson("overall"));
            assertEquals("", storage.getSyncVersion());

            // clearAll wipes all 12 tables
            storage.clearAll();
            assertEquals(0, storage.loadExamsJson().length());
            assertEquals(0, storage.loadTestsJson().length());
            assertEquals(0, storage.loadBannersJson().length());
            assertEquals(0, storage.loadBroadcastsJson().length());
            assertEquals("", storage.loadKvCache(EveStorage.KV_APP_CONFIG));
        } finally {
            storage.close();
            if (dbFile.exists()) dbFile.delete();
        }
    }

    @Test
    public void eveStorage_migratesInPlaceFromV1ToV2_preservingExistingStep1Rows() throws Exception {
        File dbFile = new File(appContext.getCacheDir(), "unit_v1_to_v2_eve_cache4.db");
        if (dbFile.exists()) dbFile.delete();
        android.database.sqlite.SQLiteDatabase rawDb =
                android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        try {
            rawDb.execSQL("CREATE TABLE eve_exams (id TEXT PRIMARY KEY, exam_name TEXT NOT NULL, category TEXT NOT NULL DEFAULT 'General', parent_exam_id TEXT NOT NULL DEFAULT '', publish_mode TEXT NOT NULL DEFAULT 'inherit', time_limit_minutes INTEGER NOT NULL DEFAULT 30, question_count INTEGER NOT NULL DEFAULT 20, test_number TEXT NOT NULL DEFAULT 'Test 1', negative_marking_text TEXT NOT NULL DEFAULT '0', last_generation_time INTEGER NOT NULL DEFAULT 0, display_order INTEGER NOT NULL DEFAULT 0, ai_language TEXT NOT NULL DEFAULT '', pinned INTEGER NOT NULL DEFAULT 0, payload_json TEXT NOT NULL, updated_at INTEGER NOT NULL DEFAULT 0);");
            rawDb.execSQL("CREATE TABLE eve_tests (id TEXT PRIMARY KEY, exam_id TEXT NOT NULL, exam_name TEXT NOT NULL DEFAULT '', test_number TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', generated_at INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'paused', question_count INTEGER NOT NULL DEFAULT 0, available_from INTEGER NOT NULL DEFAULT 0, test_kind TEXT NOT NULL DEFAULT 'full', topic_id TEXT NOT NULL DEFAULT '', topic_title TEXT NOT NULL DEFAULT '', cycle_tag TEXT NOT NULL DEFAULT '', time_limit_minutes INTEGER NOT NULL DEFAULT 0, review_status TEXT NOT NULL DEFAULT '', payload_json TEXT NOT NULL, updated_at INTEGER NOT NULL DEFAULT 0);");
            rawDb.execSQL("CREATE TABLE eve_pins (exam_id TEXT PRIMARY KEY, pinned_at INTEGER NOT NULL DEFAULT 0);");
            rawDb.execSQL("CREATE TABLE eve_attempts (id TEXT PRIMARY KEY, exam_id TEXT NOT NULL, exam_name TEXT NOT NULL DEFAULT '', category TEXT NOT NULL DEFAULT 'General', display_name TEXT NOT NULL DEFAULT 'Student', score REAL NOT NULL DEFAULT 0, total INTEGER NOT NULL DEFAULT 0, correct INTEGER NOT NULL DEFAULT 0, wrong INTEGER NOT NULL DEFAULT 0, unattempted INTEGER NOT NULL DEFAULT 0, timestamp INTEGER NOT NULL DEFAULT 0, time_taken_seconds INTEGER NOT NULL DEFAULT 0, counted INTEGER NOT NULL DEFAULT 1, payload_json TEXT NOT NULL);");
            rawDb.execSQL("CREATE TABLE eve_sessions (exam_key TEXT PRIMARY KEY, status TEXT NOT NULL DEFAULT 'RUNNING', started_at INTEGER NOT NULL DEFAULT 0, time_limit_seconds INTEGER NOT NULL DEFAULT 0, accumulated_active_seconds INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0, client_attempt_id TEXT NOT NULL DEFAULT '');");
            rawDb.execSQL("CREATE TABLE eve_leaderboard_cache (target_key TEXT PRIMARY KEY, payload_json TEXT NOT NULL, updated_at INTEGER NOT NULL DEFAULT 0);");
            rawDb.execSQL("CREATE TABLE eve_sync_meta (meta_key TEXT PRIMARY KEY, meta_value TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0);");

            rawDb.execSQL("INSERT INTO eve_exams (id, exam_name, payload_json) VALUES ('ex-v1', 'SSC V1', '{\"id\":\"ex-v1\",\"examName\":\"SSC V1\",\"publishMode\":\"live\"}');");
            rawDb.execSQL("INSERT INTO eve_tests (id, exam_id, payload_json) VALUES ('gt-v1', 'ex-v1', '{\"id\":\"gt-v1\",\"examId\":\"ex-v1\",\"status\":\"live\",\"title\":\"V1 Test\"}');");
            rawDb.execSQL("INSERT INTO eve_pins (exam_id, pinned_at) VALUES ('ex-v1', 1234);");
            rawDb.execSQL("INSERT INTO eve_attempts (id, exam_id, exam_name, payload_json) VALUES ('att-v1', 'ex-v1__gt-v1', 'SSC V1', '{\"id\":\"att-v1\",\"examId\":\"ex-v1__gt-v1\",\"examName\":\"SSC V1\",\"score\":80}');");
            rawDb.execSQL("INSERT INTO eve_sessions (exam_key, status, started_at) VALUES ('ex-v1__gt-v1', 'PAUSED', 5000);");
            rawDb.execSQL("INSERT INTO eve_leaderboard_cache (target_key, payload_json) VALUES ('overall', '{\"entries\":[]}');");
            rawDb.execSQL("INSERT INTO eve_sync_meta (meta_key, meta_value) VALUES ('sync_version', 'v1:legacy');");
            rawDb.execSQL("PRAGMA user_version = 1;");
        } finally {
            rawDb.close();
        }

        EveStorage upgraded = EveStorage.createIsolatedForTest(0, dbFile);
        try {
            assertEquals(2, upgraded.getSchemaVersion());
            // Existing Step 1 rows must survive the v1 -> v2 upgrade intact
            assertEquals(1, upgraded.loadExamsJson().length());
            assertEquals("ex-v1", upgraded.loadExamsJson().getJSONObject(0).getString("id"));
            assertEquals(1, upgraded.loadTestsJson().length());
            assertEquals("gt-v1", upgraded.loadTestsJson().getJSONObject(0).getString("id"));
            assertEquals(Collections.singleton("ex-v1"), upgraded.loadPinnedExamIds());
            assertEquals(1, upgraded.loadAttempts().size());
            assertTrue(upgraded.loadSessions().get("ex-v1__gt-v1").isPaused());
            assertTrue(upgraded.loadLeaderboardJson("overall").contains("entries"));
            assertEquals("v1:legacy", upgraded.getSyncVersion());

            // All 5 new v2 tables must be created and writable immediately
            upgraded.saveBroadcasts(new JSONArray().put(new JSONObject().put("id", "bc-mig").put("title", "Hi").put("message", "World")));
            upgraded.savePolls(new JSONArray().put(new JSONObject().put("id", "pl-mig").put("question", "Q?").put("options", new JSONArray().put("A").put("B"))));
            upgraded.saveBanners(new JSONArray().put(new JSONObject().put("id", "bn-mig").put("imageUrl", "https://eve.app/1.png")));
            upgraded.saveBookmarks(new JSONArray().put(new JSONObject().put("questionId", "q-mig").put("questionText", "Saved?")));
            upgraded.saveKvCache(EveStorage.KV_APP_CONFIG, "{\"announcementChannelName\":\"Upgraded\"}", false);

            assertEquals(1, upgraded.loadBroadcastsJson().length());
            assertEquals(1, upgraded.loadPollsJson().length());
            assertEquals(1, upgraded.loadBannersJson().length());
            assertEquals(1, upgraded.loadBookmarksJson().length());
            assertTrue(upgraded.loadKvCache(EveStorage.KV_APP_CONFIG).contains("Upgraded"));
        } finally {
            upgraded.close();
            if (dbFile.exists()) dbFile.delete();
        }
    }

    @Test
    public void eveExamRepository_usesSingleDeltaSyncEndpoint_hydratesColdAndHandlesUnchangedAnd404Fallback() throws Exception {
        File dbFile = new File(appContext.getCacheDir(), "unit_repo_sync_eve_cache4.db");
        if (dbFile.exists()) dbFile.delete();
        EveStorage storage = EveStorage.createIsolatedForTest(0, dbFile);
        try {
            List<String> syncPaths = Collections.synchronizedList(new ArrayList<>());
            EveExamRepository.BackendGateway gateway = new EveExamRepository.BackendGateway() {
                @Override
                public EveBackendClient.AppConfigResult fetchPublicAppConfig() {
                    return null;
                }

                @Override
                public JSONObject getPublicJsonRoot(String path) {
                    return new JSONObject();
                }

                @Override
                public JSONObject getJsonRoot(String path, String firebaseIdToken) {
                    syncPaths.add(path);
                    try {
                        if ("/api/sync".equals(path)) {
                            return new JSONObject()
                                    .put("success", true)
                                    .put("unchanged", false)
                                    .put("version", "v1:server-1")
                                    .put("exams", new JSONArray()
                                            .put(new JSONObject()
                                                    .put("id", "ex-1")
                                                    .put("examName", "UPSC CSE")
                                                    .put("category", "UPSC")
                                                    .put("publishMode", "live"))
                                            .put(new JSONObject()
                                                    .put("id", "ex-1-sub")
                                                    .put("examName", "CSAT")
                                                    .put("parentExamId", "ex-1")
                                                    .put("category", "UPSC")
                                                    .put("publishMode", "live")))
                                    .put("tests", new JSONArray().put(new JSONObject()
                                            .put("id", "gt-pyq-1")
                                            .put("examId", "ex-1")
                                            .put("title", "GS PYQ 2024")
                                            .put("status", "live")
                                            .put("testKind", "pyq")
                                            .put("questionCount", 100)
                                            .put("generatedAt", 1000L)))
                                    .put("pinnedExamIds", new JSONArray().put("ex-1"))
                                    .put("attempts", new JSONArray().put(new JSONObject()
                                            .put("id", "att-upsc-1")
                                            .put("examId", "ex-1__gt-pyq-1")
                                            .put("examName", "UPSC CSE")
                                            .put("score", 92.0)
                                            .put("total", 100)
                                            .put("timestamp", 2000L)))
                                    .put("sessions", new JSONArray().put(new JSONObject()
                                            .put("examId", "ex-1__gt-pyq-2")
                                            .put("status", "RUNNING")
                                            .put("startedAt", 3000L)
                                            .put("timeLimitSeconds", 7200)
                                            .put("updatedAt", 3000L)))
                                    .put("broadcasts", new JSONArray().put(new JSONObject()
                                            .put("id", "bc-sync-1")
                                            .put("title", "Sync Notice")
                                            .put("message", "All tests updated")
                                            .put("sentAt", 4000L)))
                                    .put("polls", new JSONArray().put(new JSONObject()
                                            .put("id", "pl-sync-1")
                                            .put("question", "Mock Ready?")
                                            .put("options", new JSONArray().put("Yes").put("No"))
                                            .put("active", true)
                                            .put("createdAt", 4500L)))
                                    .put("banners", new JSONArray().put(new JSONObject()
                                            .put("id", "bn-sync-1")
                                            .put("imageUrl", "https://eve.app/bn.png")
                                            .put("order", 1)
                                            .put("active", true)))
                                    .put("bookmarks", new JSONArray().put(new JSONObject()
                                            .put("questionId", "q-sync-bm-1")
                                            .put("examId", "ex-1")
                                            .put("examName", "UPSC CSE")
                                            .put("questionText", "Saved Q")
                                            .put("personalNote", "Read again")
                                            .put("bookmarkedAt", 5000L)))
                                    .put("appConfig", new JSONObject()
                                            .put("announcementChannelName", "EVE Sync Channel"));
                        }
                        if (path.startsWith("/api/sync?sinceVersion=v1%3Aserver-1")) {
                            return new JSONObject()
                                    .put("success", true)
                                    .put("unchanged", true)
                                    .put("version", "v1:server-1");
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    return new JSONObject();
                }
            };

            EveExamRepository repo = new EveExamRepository(
                    new EveBackendClient(), gateway, false, cb -> cb.onComplete("jwt-1", ""), storage);

            CountDownLatch firstLoad = new CountDownLatch(1);
            EveExamRepository.CatalogListener l1 = result -> {
                if (result != null && result.state == EveExamModels.LoadState.LOADED) {
                    firstLoad.countDown();
                }
            };
            repo.addListener(l1);
            repo.loadExams(false);
            long deadline = System.currentTimeMillis() + 5_000L;
            while (firstLoad.getCount() > 0 && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10L);
            }
            assertEquals(0L, firstLoad.getCount());
            repo.removeListener(l1);

            assertEquals(1, syncPaths.size());
            assertEquals("/api/sync", syncPaths.get(0));
            assertEquals("v1:server-1", storage.getSyncVersion());
            assertEquals(1, repo.getSubExamsForParent("ex-1").size());
            assertEquals(1, repo.getCachedTestsForExam("ex-1").size());
            assertEquals(1, repo.getCachedAttemptHistory().size());
            assertNotNull(repo.getActiveSessionForKey("ex-1__gt-pyq-2"));
            assertEquals(1, repo.getCachedBroadcasts().size());
            assertEquals(1, repo.getCachedActivePolls().size());
            assertEquals(1, repo.getCachedBanners().size());
            assertEquals(1, repo.getCachedBookmarks().size());
            assertEquals("EVE Sync Channel", repo.getCachedAppConfig().announcementChannelName);

            // Second forceRefresh sends ?sinceVersion=v1:server-1 and receives unchanged=true
            CountDownLatch secondLoad = new CountDownLatch(1);
            EveExamRepository.CatalogListener l2 = result -> {
                if (result != null && result.state == EveExamModels.LoadState.LOADED) {
                    secondLoad.countDown();
                }
            };
            repo.addListener(l2);
            repo.loadExams(true);
            deadline = System.currentTimeMillis() + 5_000L;
            while (secondLoad.getCount() > 0 && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10L);
            }
            assertEquals(0L, secondLoad.getCount());
            repo.removeListener(l2);
            assertEquals(2, syncPaths.size());
            assertTrue(syncPaths.get(1).startsWith("/api/sync?sinceVersion="));

            // Cold repository hydrates everything instantaneously from EveStorage without any network call
            EveExamRepository coldRepo = new EveExamRepository(
                    new EveBackendClient(), gateway, false, cb -> cb.onComplete(null, ""), storage);
            coldRepo.hydrateFromDiskCache();
            assertEquals(EveExamModels.LoadState.LOADED, coldRepo.getCurrentResult().state);
            assertTrue(coldRepo.getCurrentResult().exams.get(0).isPinned);
            assertEquals(1, coldRepo.getSubExamsForParent("ex-1").size());
            assertEquals(1, coldRepo.getCachedTestsForExam("ex-1").size());
            assertEquals(1, coldRepo.getCachedAttemptHistory().size());
            assertNotNull(coldRepo.getActiveSessionForKey("ex-1__gt-pyq-2"));
            assertEquals(1, coldRepo.getCachedBroadcasts().size());
            assertEquals(1, coldRepo.getCachedActivePolls().size());
            assertEquals(1, coldRepo.getCachedBanners().size());
            assertEquals(1, coldRepo.getCachedBookmarks().size());
            assertEquals("EVE Sync Channel", coldRepo.getCachedAppConfig().announcementChannelName);

            // 404 from /api/sync falls back to legacy endpoints and saves into EveStorage
            File fallbackDbFile = new File(appContext.getCacheDir(), "unit_fallback_eve_cache4.db");
            if (fallbackDbFile.exists()) fallbackDbFile.delete();
            EveStorage fallbackStorage = EveStorage.createIsolatedForTest(0, fallbackDbFile);
            try {
                EveBackendClient fallbackClient = new EveBackendClient(
                        "https://eve-backend.anyqueairdrop.workers.dev",
                        (method, url, token, body) -> {
                            if (url.contains("/api/sync")) {
                                return new EveBackendClient.HttpResponse(404, "{\"error\":\"Route not found\"}");
                            }
                            if (url.contains("/api/exams")) {
                                return new EveBackendClient.HttpResponse(200,
                                        "{\"success\":true,\"data\":[{\"id\":\"ex-fb\",\"examName\":\"Fallback Exam\",\"category\":\"SSC\",\"publishMode\":\"live\"}]}");
                            }
                            if (url.contains("/api/generated-tests")) {
                                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":[]}");
                            }
                            if (url.contains("/api/pins")) {
                                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":[\"ex-fb\"]}");
                            }
                            return new EveBackendClient.HttpResponse(404, "{}");
                        });
                EveExamRepository fbRepo = new EveExamRepository(
                        fallbackClient, null, false, cb -> cb.onComplete("jwt-fb", ""), fallbackStorage);
                CountDownLatch fbLatch = new CountDownLatch(1);
                EveExamRepository.CatalogListener fbListener = res -> {
                    if (res != null && res.state == EveExamModels.LoadState.LOADED) {
                        fbLatch.countDown();
                    }
                };
                fbRepo.addListener(fbListener);
                fbRepo.loadExams(false);
                long fbDeadline = System.currentTimeMillis() + 5_000L;
                while (fbLatch.getCount() > 0 && System.currentTimeMillis() < fbDeadline) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle();
                    Thread.sleep(10L);
                }
                assertEquals(0L, fbLatch.getCount());
                fbRepo.removeListener(fbListener);
                assertEquals("ex-fb", fallbackStorage.loadExamsJson().getJSONObject(0).getString("id"));
                assertTrue(fallbackStorage.loadPinnedExamIds().contains("ex-fb"));
            } finally {
                fallbackStorage.close();
                if (fallbackDbFile.exists()) fallbackDbFile.delete();
            }
        } finally {
            storage.close();
            if (dbFile.exists()) dbFile.delete();
        }
    }
}
