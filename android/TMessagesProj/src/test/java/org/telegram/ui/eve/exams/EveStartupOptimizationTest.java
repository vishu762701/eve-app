package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM regression tests for EVE Android startup optimizations:
 * 1. Single-flight request coalescing & 25s freshness TTL + invalidation for /api/app-config & /api/banners.
 * 2. Pure in-memory getCachedAnnouncementChannelSummary() before disk hydration completes.
 * 3. Non-blocking announcement channel summary fan-out reusing deduplicated fetchAppConfig().
 * 4. Deferred EveAuthManager initialization off the synchronous cold-start path.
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
public class EveStartupOptimizationTest {

    private Context appContext;

    @Before
    public void setUp() {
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
        EveStorage.getInstance(0).clearAll();
        appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE).edit().clear().commit();
    }

    private static void awaitMainCallbacks(AtomicInteger completedCount, int expectedCount) throws Exception {
        long deadlineMs = System.currentTimeMillis() + 5_000L;
        while (completedCount.get() < expectedCount && System.currentTimeMillis() < deadlineMs) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10L);
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Timed out waiting for async repository callbacks", expectedCount, completedCount.get());
    }

    private static EveBackendClient.AppConfigResult buildConfig(String channelName) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("maintenanceMode", false);
        obj.put("announcementChannelName", channelName);
        obj.put("serverTime", 1_760_000_000_000L);
        return EveBackendClient.AppConfigResult.fromJson(obj);
    }

    private static JSONObject buildBannersRoot(String label) throws Exception {
        JSONObject banner = new JSONObject();
        banner.put("id", "b1");
        banner.put("linkLabel", label);
        banner.put("imageUrl", "https://example.com/banner.png");
        banner.put("active", true);
        JSONArray arr = new JSONArray();
        arr.put(banner);
        JSONObject root = new JSONObject();
        root.put("data", arr);
        return root;
    }

    @Test
    public void concurrentFetchAppConfigAndLoadActiveBanners_coalesceAndRespectTtlAndInvalidation() throws Exception {
        AtomicInteger appConfigCalls = new AtomicInteger(0);
        AtomicInteger bannersCalls = new AtomicInteger(0);
        CountDownLatch appConfigStarted = new CountDownLatch(1);
        CountDownLatch bannersStarted = new CountDownLatch(1);
        CountDownLatch releaseAppConfig = new CountDownLatch(1);
        CountDownLatch releaseBanners = new CountDownLatch(1);

        EveExamRepository.BackendGateway gateway = new EveExamRepository.BackendGateway() {
            @Override
            public EveBackendClient.AppConfigResult fetchPublicAppConfig() throws EveBackendClient.BackendException {
                int count = appConfigCalls.incrementAndGet();
                appConfigStarted.countDown();
                if (count == 1) {
                    try {
                        releaseAppConfig.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                try {
                    return buildConfig("Notice-" + count);
                } catch (Exception e) {
                    throw new EveBackendClient.BackendException(
                            500, "/api/app-config", "TEST_ERROR",
                            EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, e.getMessage());
                }
            }

            @Override
            public JSONObject getPublicJsonRoot(String path) throws EveBackendClient.BackendException {
                int count = bannersCalls.incrementAndGet();
                bannersStarted.countDown();
                if (count == 1) {
                    try {
                        releaseBanners.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                try {
                    return buildBannersRoot("Banner-" + count);
                } catch (Exception e) {
                    throw new EveBackendClient.BackendException(
                            500, path, "TEST_ERROR",
                            EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, e.getMessage());
                }
            }

            @Override
            public JSONObject getJsonRoot(String path, String firebaseIdToken) {
                return new JSONObject();
            }
        };

        EveExamRepository repo = new EveExamRepository(new EveBackendClient(), gateway, false, cb -> cb.onComplete(null, ""));

        // 1. Concurrent callers coalesce onto 1 active /api/app-config and 1 active /api/banners request.
        int callers = 5;
        AtomicInteger cfgDone = new AtomicInteger(0);
        List<String> channelNames = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < callers; i++) {
            repo.fetchAppConfig((cfg, err) -> {
                channelNames.add(cfg != null ? cfg.announcementChannelName : "");
                cfgDone.incrementAndGet();
            });
        }
        assertTrue(appConfigStarted.await(3, TimeUnit.SECONDS));
        releaseAppConfig.countDown();
        awaitMainCallbacks(cfgDone, callers);
        assertEquals(1, appConfigCalls.get());
        assertEquals(callers, channelNames.size());
        for (String name : channelNames) {
            assertEquals("Notice-1", name);
        }

        AtomicInteger bannerDone = new AtomicInteger(0);
        List<String> bannerLabels = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < callers; i++) {
            repo.loadActiveBanners((banners, err) -> {
                bannerLabels.add(banners != null && !banners.isEmpty() ? banners.get(0).linkLabel : "");
                bannerDone.incrementAndGet();
            });
        }
        assertTrue(bannersStarted.await(3, TimeUnit.SECONDS));
        releaseBanners.countDown();
        awaitMainCallbacks(bannerDone, callers);
        assertEquals(1, bannersCalls.get());
        for (String label : bannerLabels) {
            assertEquals("Banner-1", label);
        }

        // 2. Freshness TTL prevents duplicate network fetches on non-forced calls.
        AtomicInteger ttlDone = new AtomicInteger(0);
        repo.fetchAppConfig((cfg, err) -> ttlDone.incrementAndGet());
        repo.loadActiveBanners((banners, err) -> ttlDone.incrementAndGet());
        awaitMainCallbacks(ttlDone, 2);
        assertEquals(1, appConfigCalls.get());
        assertEquals(1, bannersCalls.get());

        // 3. forceRefresh = true bypasses TTL.
        AtomicInteger forceDone = new AtomicInteger(0);
        repo.fetchAppConfig(true, (cfg, err) -> {
            assertEquals("Notice-2", cfg.announcementChannelName);
            forceDone.incrementAndGet();
        });
        repo.loadActiveBanners(true, (banners, err) -> {
            assertEquals("Banner-2", banners.get(0).linkLabel);
            forceDone.incrementAndGet();
        });
        awaitMainCallbacks(forceDone, 2);
        assertEquals(2, appConfigCalls.get());
        assertEquals(2, bannersCalls.get());

        // 4. Admin mutation invalidations reset TTLs and trigger fresh backend fetches.
        repo.invalidateMemoryCachesOnAdminMutation(true);
        repo.invalidateContentCachesOnAdminMutation();
        AtomicInteger invalidDone = new AtomicInteger(0);
        repo.fetchAppConfig((cfg, err) -> {
            assertEquals("Notice-3", cfg.announcementChannelName);
            invalidDone.incrementAndGet();
        });
        repo.loadActiveBanners((banners, err) -> {
            assertEquals("Banner-3", banners.get(0).linkLabel);
            invalidDone.incrementAndGet();
        });
        awaitMainCallbacks(invalidDone, 2);
        assertEquals(3, appConfigCalls.get());
        assertEquals(3, bannersCalls.get());

        // 5. Expired TTL triggers fresh backend fetches on non-forced calls.
        repo.expireStartupTtlsForTest();
        AtomicInteger expiredDone = new AtomicInteger(0);
        repo.fetchAppConfig((cfg, err) -> expiredDone.incrementAndGet());
        repo.loadActiveBanners((banners, err) -> expiredDone.incrementAndGet());
        awaitMainCallbacks(expiredDone, 2);
        assertEquals(4, appConfigCalls.get());
        assertEquals(4, bannersCalls.get());
    }

    @Test
    public void coldGetCachedAnnouncementChannelSummary_isPureInMemoryBeforeHydration() throws Exception {
        long oldSeenMs = 1_000L;
        EveStorage db = EveStorage.getInstance(0);
        db.saveKvCache(EveStorage.KV_LAST_SEEN_ANNOUNCEMENT_MS, String.valueOf(oldSeenMs), true);

        JSONArray broadcasts = new JSONArray();
        JSONObject bc = new JSONObject();
        bc.put("id", "bc1");
        bc.put("title", "Mock Schedule");
        bc.put("message", "Live today");
        bc.put("sentAt", 5_000L);
        broadcasts.put(bc);

        JSONArray polls = new JSONArray();
        JSONObject poll = new JSONObject();
        poll.put("id", "p1");
        poll.put("question", "Ready?");
        JSONArray opts = new JSONArray();
        opts.put("Yes");
        opts.put("No");
        poll.put("options", opts);
        poll.put("active", true);
        poll.put("createdAt", 6_000L);
        polls.put(poll);

        db.saveKvCache(EveStorage.KV_APP_CONFIG, buildConfig("EVE Broadcasts").toJson().toString(), false);
        db.saveBroadcasts(broadcasts);
        db.savePolls(polls);

        EveExamRepository.BackendGateway noopGateway = new EveExamRepository.BackendGateway() {
            @Override public EveBackendClient.AppConfigResult fetchPublicAppConfig() { return null; }
            @Override public JSONObject getPublicJsonRoot(String path) { return new JSONObject(); }
            @Override public JSONObject getJsonRoot(String path, String firebaseIdToken) { return new JSONObject(); }
        };

        EveExamRepository repo = new EveExamRepository(new EveBackendClient(), noopGateway, false, cb -> cb.onComplete(null, ""));

        AtomicInteger prefsLookupCount = new AtomicInteger(0);
        ApplicationLoader.applicationContext = new ContextWrapper(appContext) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                prefsLookupCount.incrementAndGet();
                return super.getSharedPreferences(name, mode);
            }
        };

        try {
            // Cold call before background hydration: zero disk/prefs reads, returns null cleanly.
            assertNull(repo.getCachedAnnouncementChannelSummary());
            assertEquals(0, prefsLookupCount.get());
        } finally {
            ApplicationLoader.applicationContext = appContext;
        }

        // Background hydration populates cachedChannelSummary in memory.
        repo.hydrateFromDiskCache();
        EveExamRepository.AnnouncementChannelSummary hydrated = repo.getCachedAnnouncementChannelSummary();
        assertNotNull(hydrated);
        assertEquals("EVE Broadcasts", hydrated.channelName);
        assertEquals("Poll: Ready?", hydrated.latestPreview);
        assertEquals(2, hydrated.unreadCount);
    }

    @Test
    public void concurrentLoadAnnouncementChannelSummary_reusesFetchAppConfigWithoutDeadlock() throws Exception {
        AtomicInteger appConfigCalls = new AtomicInteger(0);
        AtomicInteger broadcastsCalls = new AtomicInteger(0);
        AtomicInteger pollsCalls = new AtomicInteger(0);
        CountDownLatch appConfigGate = new CountDownLatch(1);
        CountDownLatch appConfigEntered = new CountDownLatch(1);

        EveExamRepository.BackendGateway gateway = new EveExamRepository.BackendGateway() {
            @Override
            public EveBackendClient.AppConfigResult fetchPublicAppConfig() throws EveBackendClient.BackendException {
                appConfigCalls.incrementAndGet();
                appConfigEntered.countDown();
                try {
                    appConfigGate.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                try {
                    return buildConfig("EVE Notices");
                } catch (Exception e) {
                    throw new EveBackendClient.BackendException(
                            500, "/api/app-config", "TEST_ERROR",
                            EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, e.getMessage());
                }
            }

            @Override
            public JSONObject getPublicJsonRoot(String path) {
                return new JSONObject();
            }

            @Override
            public JSONObject getJsonRoot(String path, String firebaseIdToken) throws EveBackendClient.BackendException {
                try {
                    if (path.startsWith("/api/broadcasts")) {
                        broadcastsCalls.incrementAndGet();
                        JSONObject bc = new JSONObject();
                        bc.put("id", "b1");
                        bc.put("title", "Update");
                        bc.put("message", "Exam live");
                        bc.put("sentAt", 10_000L);
                        JSONArray arr = new JSONArray();
                        arr.put(bc);
                        JSONObject root = new JSONObject();
                        root.put("data", arr);
                        return root;
                    }
                    if (path.startsWith("/api/polls")) {
                        pollsCalls.incrementAndGet();
                        JSONObject p = new JSONObject();
                        p.put("id", "poll1");
                        p.put("question", "Mock difficulty?");
                        JSONArray opts = new JSONArray();
                        opts.put("Easy");
                        opts.put("Moderate");
                        p.put("options", opts);
                        p.put("active", true);
                        p.put("createdAt", 20_000L);
                        JSONArray arr = new JSONArray();
                        arr.put(p);
                        JSONObject root = new JSONObject();
                        root.put("data", arr);
                        return root;
                    }
                    return new JSONObject();
                } catch (Exception e) {
                    throw new EveBackendClient.BackendException(
                            500, path, "TEST_ERROR",
                            EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, e.getMessage());
                }
            }
        };

        EveExamRepository repo = new EveExamRepository(
                new EveBackendClient(),
                gateway,
                false,
                cb -> cb.onComplete("fake-firebase-token", ""));

        int summaryCallers = 8;
        AtomicInteger completed = new AtomicInteger(0);
        List<EveExamRepository.AnnouncementChannelSummary> summaries = Collections.synchronizedList(new ArrayList<>());

        repo.fetchAppConfig((cfg, err) -> {
            assertNotNull(cfg);
            assertEquals("EVE Notices", cfg.announcementChannelName);
            completed.incrementAndGet();
        });
        for (int i = 0; i < summaryCallers; i++) {
            repo.loadAnnouncementChannelSummary((summary, err) -> {
                summaries.add(summary);
                completed.incrementAndGet();
            });
        }

        assertTrue(appConfigEntered.await(3, TimeUnit.SECONDS));
        appConfigGate.countDown();
        awaitMainCallbacks(completed, 1 + summaryCallers);

        assertEquals(1, appConfigCalls.get());
        assertEquals(1, broadcastsCalls.get());
        assertEquals(1, pollsCalls.get());
        assertEquals(summaryCallers, summaries.size());
        for (EveExamRepository.AnnouncementChannelSummary s : summaries) {
            assertNotNull(s);
            assertEquals("EVE Notices", s.channelName);
            assertEquals("Poll: Mock difficulty?", s.latestPreview);
            assertEquals(2, s.unreadCount);
        }
    }

    @Test
    public void eveAuthManager_deferredInitDoesNotRunSynchronouslyOnGetEffectiveUiUserId() throws Exception {
        EveUserProfile profile = new EveUserProfile(
                "uid-123",
                "EVE-999",
                "Test Student",
                "student@example.com",
                "",
                "google",
                true,
                EveUserProfile.STATUS_ACTIVE,
                false,
                "student99",
                "SSC",
                "",
                1000L,
                1000L,
                1000L,
                true);
        appContext.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE)
                .edit()
                .putString("cached_profile_json", profile.toJson().toString())
                .commit();

        Field instanceField = EveAuthManager.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        Field initializedField = EveAuthManager.class.getDeclaredField("initialized");
        initializedField.setAccessible(true);

        Object previousInstance = instanceField.get(null);
        try {
            instanceField.set(null, null);
            EveAuthManager manager = EveAuthManager.getInstance();
            assertFalse("Constructor must not eagerly initialize Firebase", initializedField.getBoolean(manager));

            boolean signedIn = manager.isSignedInAccount();
            assertFalse("Unactivated Telegram account must not count as signed-in without Firebase init", signedIn);
            assertNull("getCachedProfile must not expose profile when Telegram is unactivated", manager.getCachedProfile());
            assertFalse("isSignedInAccount/getCachedProfile must stay fast and not trigger sync Firebase init", initializedField.getBoolean(manager));
        } finally {
            instanceField.set(null, previousInstance);
        }
    }

    @Test
    public void examsColdOpen_singleFlightHydrationAndAntiFlickerEqualCheck() throws Exception {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());

        File tempDb = new File(appContext.getCacheDir(), "test_cold_open_eve_cache4.db");
        if (tempDb.exists()) tempDb.delete();
        EveStorage testStorage = EveStorage.createIsolatedForTest(0, tempDb);
        try {
            JSONArray examsArr = new JSONArray().put(new JSONObject()
                    .put("id", "ex-ssc-1")
                    .put("examName", "SSC CGL")
                    .put("category", "SSC")
                    .put("timeLimitMinutes", 60)
                    .put("questionCount", 100)
                    .put("publishMode", "live"));
            testStorage.applySyncSnapshot("v1:cold", examsArr, new JSONArray(), new JSONArray(), new JSONArray(), new JSONArray());

            EveExamRepository.BackendGateway noopGateway = new EveExamRepository.BackendGateway() {
                @Override public EveBackendClient.AppConfigResult fetchPublicAppConfig() { return null; }
                @Override public JSONObject getPublicJsonRoot(String path) { return new JSONObject(); }
                @Override public JSONObject getJsonRoot(String path, String firebaseIdToken) { return new JSONObject(); }
            };

            EveExamRepository repo = new EveExamRepository(
                    new EveBackendClient(), noopGateway, false, cb -> cb.onComplete(null, ""), testStorage);
            assertFalse(repo.isDiskHydrated());
            repo.hydrateFromDiskCache();
            assertTrue(repo.isDiskHydrated());
            // Calling hydrateFromDiskCache again is a single-flight no-op
            repo.hydrateFromDiskCache();
            EveExamModels.ExamCatalogResult hydrated = repo.getCurrentResult();
            assertEquals(EveExamModels.LoadState.LOADED, hydrated.state);
            assertEquals(1, hydrated.exams.size());
            assertEquals("ex-ssc-1", hydrated.exams.get(0).id);

            // Equal ExamCatalogResult instances must not trigger redundant adapter updates
            EveExamModels.ExamCatalogResult duplicate = new EveExamModels.ExamCatalogResult(
                    EveExamModels.LoadState.LOADED,
                    new ArrayList<>(hydrated.exams),
                    "");
            java.lang.reflect.Method eqMethod = org.telegram.ui.DialogsActivity.class.getDeclaredMethod(
                    "areExamCatalogResultsEqual",
                    EveExamModels.ExamCatalogResult.class,
                    EveExamModels.ExamCatalogResult.class);
            eqMethod.setAccessible(true);
            assertTrue((Boolean) eqMethod.invoke(null, hydrated, duplicate));
        } finally {
            testStorage.close();
            if (tempDb.exists()) tempDb.delete();
        }
    }

    @Test
    public void ensureCatalogHydratedSync_populatesCatalogImmediatelyAndLeaderboardUsesSingleHttpCall() throws Exception {
        File tempDb = new File(appContext.getCacheDir(), "test_sync_lb_eve_cache4.db");
        if (tempDb.exists()) tempDb.delete();
        EveStorage testStorage = EveStorage.createIsolatedForTest(0, tempDb);
        try {
            JSONArray examsArr = new JSONArray().put(new JSONObject()
                    .put("id", "ex-sync-1")
                    .put("examName", "UPSC Prelims")
                    .put("category", "UPSC")
                    .put("timeLimitMinutes", 120)
                    .put("questionCount", 100)
                    .put("publishMode", "live"));
            testStorage.applySyncSnapshot("v1:sync", examsArr, new JSONArray(), new JSONArray(), new JSONArray(), new JSONArray());

            List<String> requestedUrls = new ArrayList<>();
            EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
                requestedUrls.add(url);
                if (url.contains("/api/leaderboard?examId=overall") && url.contains("includeStats=1")) {
                    return new EveBackendClient.HttpResponse(200, "{"
                            + "\"success\":true,"
                            + "\"data\":[{\"userId\":\"u1\",\"examId\":\"overall\",\"examName\":\"Overall\",\"displayName\":\"Topper\",\"score\":98,\"total\":100,\"accuracy\":98,\"timestamp\":1000}],"
                            + "\"stats\":{\"participants\":12,\"topperScore\":98,\"averageScore\":70,\"myRank\":3,\"myScore\":84,\"myPercentile\":81.8}"
                            + "}");
                }
                return new EveBackendClient.HttpResponse(404, "{}");
            });

            EveExamRepository repo = new EveExamRepository(
                    client, null, false, cb -> cb.onComplete("jwt-test", ""), testStorage);
            repo.ensureCatalogHydratedSync();
            EveExamModels.ExamCatalogResult syncResult = repo.getCurrentResult();
            assertEquals(EveExamModels.LoadState.LOADED, syncResult.state);
            assertEquals(1, syncResult.exams.size());
            assertEquals("ex-sync-1", syncResult.exams.get(0).id);

            // Single-call leaderboard fetch (on worker thread like production) & immediate SQLite hydration
            final EveExamModels.LeaderboardBundle[] fetchedRef = new EveExamModels.LeaderboardBundle[1];
            final Exception[] fetchErr = new Exception[1];
            Thread bgFetch = new Thread(() -> {
                try {
                    fetchedRef[0] = repo.fetchLeaderboardWithToken("overall", "jwt-test");
                } catch (Exception e) {
                    fetchErr[0] = e;
                }
            });
            bgFetch.start();
            bgFetch.join(5_000L);
            if (fetchErr[0] != null) {
                throw fetchErr[0];
            }
            EveExamModels.LeaderboardBundle fetched = fetchedRef[0];
            assertEquals(1, requestedUrls.size());
            assertTrue(requestedUrls.get(0).contains("includeStats=1"));
            assertNotNull(fetched);
            assertEquals(1, fetched.entries.size());
            assertNotNull(fetched.stats);
            assertEquals(12, fetched.stats.participants);
            assertEquals(Integer.valueOf(3), fetched.stats.myRank);

            // Fresh repo reading from EveStorage on cold start must hydrate synchronously
            EveExamRepository coldRepo = new EveExamRepository(
                    client, null, false, cb -> cb.onComplete("jwt-test", ""), testStorage);
            EveExamModels.LeaderboardBundle dbCached = coldRepo.getCachedLeaderboard("overall");
            assertNotNull("Main-thread getCachedLeaderboard must hydrate synchronously from EveStorage", dbCached);
            assertEquals(1, dbCached.entries.size());
            assertNotNull(dbCached.stats);
            assertEquals(Integer.valueOf(3), dbCached.stats.myRank);

            // Theme update must preserve cached leaderboard for instant SWR instead of dropping to shimmer
            coldRepo.onLeaderboardThemeUpdated(null, EveExamModels.LeaderboardTheme.EMPTY, true);
            assertNotNull(coldRepo.getCachedLeaderboard("overall"));

            // Parse & cache attempt sessions cleanly
            java.util.Map<String, EveExamModels.AttemptSessionSummary> parsedSessions = EveExamRepository.parseAttemptSessions(
                    new org.json.JSONArray().put(new org.json.JSONObject()
                            .put("examId", "ex-sync-1__gt-1")
                            .put("status", "PAUSED")
                            .put("startedAt", 1000L)
                            .put("timeLimitSeconds", 1800)
                            .put("accumulatedActiveSeconds", 300)
                            .put("updatedAt", 1300L)
                            .put("clientAttemptId", "cid-sync")));
            assertEquals(1, parsedSessions.size());
            assertTrue(parsedSessions.get("ex-sync-1__gt-1").isPaused());

            // Admin exam mutation triggers immediate refresh for attached listeners and clears sync version.
            AtomicInteger syncCalls = new AtomicInteger(0);
            EveExamRepository liveRepo = new EveExamRepository(
                    client,
                    new EveExamRepository.BackendGateway() {
                        @Override public EveBackendClient.AppConfigResult fetchPublicAppConfig() { return null; }
                        @Override public JSONObject getPublicJsonRoot(String path) { return new JSONObject(); }
                        @Override public JSONObject getJsonRoot(String path, String firebaseIdToken) throws EveBackendClient.BackendException {
                            syncCalls.incrementAndGet();
                            try {
                                return new JSONObject().put("version", "v2:sync")
                                        .put("exams", new JSONArray().put(new JSONObject()
                                                .put("id", "ex-new")
                                                .put("examName", "New Exam Live")
                                                .put("category", "SSC")
                                                .put("timeLimitMinutes", 60)
                                                .put("questionCount", 100)
                                                .put("publishMode", "live")))
                                        .put("tests", new JSONArray());
                            } catch (org.json.JSONException e) {
                                throw new RuntimeException(e);
                            }
                        }
                    },
                    false,
                    cb -> cb.onComplete("jwt-test", ""),
                    testStorage);
            CountDownLatch refreshLatch = new CountDownLatch(1);
            liveRepo.addListener(res -> {
                if (res != null && res.exams != null && !res.exams.isEmpty()
                        && "ex-new".equals(res.exams.get(0).id)) {
                    refreshLatch.countDown();
                }
            });
            liveRepo.invalidateMemoryCachesOnAdminMutation(false);
            long deadline = System.currentTimeMillis() + 5_000L;
            while (refreshLatch.getCount() > 0 && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10L);
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("Listener refresh latch must fire on admin mutation", 0, refreshLatch.getCount());
            assertTrue(syncCalls.get() >= 1);
        } finally {
            testStorage.close();
            if (tempDb.exists()) tempDb.delete();
        }
    }
}
