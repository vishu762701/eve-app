package org.telegram.ui.eve;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminConfigSubScreens;
import org.telegram.ui.eve.admin.EveAdminControlCenterActivity;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.admin.EveAdminMaintenanceConfigFragment;
import org.telegram.ui.eve.admin.EveAdminMission5FragmentsSmokeTest;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveHiddenAdminPortalFragment;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveMaintenanceFragment;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;
import org.telegram.ui.eve.exams.EveTestPlayerFragment;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pack 1 hardening & regression JVM suite:
 * 1. Direct hidden admin entry (/api/auth/me verification contract + non-admin revocation)
 * 2. Admin Dashboard Smart Action-Required Strip + zero Min v1 clutter
 * 3. Clean 4+1 Maintenance & App Config Hub + clean MaintenanceSubFragment + bilingual presets
 * 4. Strict 503 MAINTENANCE_ACTIVE discrimination vs generic 502/503/52x errors
 * 5. Active EveTestPlayerFragment protection + 0-10s expiry recheck jitter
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
                EveAdminLeaderboardThemeTest.ShadowLocationController.class,
                EveAdminMission5FragmentsSmokeTest.ShadowResLottieMeta.class,
                EveAdminMission5FragmentsSmokeTest.ShadowRLottieDrawable.class
        }
)
public class EvePack1HardeningTest {

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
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
    }

    @Test
    public void backendClient_discriminatesStrictMaintenance503FromGenericErrors() throws Exception {
        java.lang.reflect.Field observerField = EveBackendClient.class.getDeclaredField("maintenanceSignalObserver");
        observerField.setAccessible(true);
        java.lang.reflect.Field listenerField = EveBackendClient.class.getDeclaredField("maintenanceSignalListener");
        listenerField.setAccessible(true);
        java.lang.reflect.Field lastSignalField = EveBackendClient.class.getDeclaredField("lastMaintenanceSignal");
        lastSignalField.setAccessible(true);

        Object prevObserver = observerField.get(null);
        Object prevListener = listenerField.get(null);
        Object prevLastSignal = lastSignalField.get(null);
        EveBackendClient.AppConfigResult prevRepoCfg = EveExamRepository.getInstance().getCachedAppConfig();

        EveBackendClient.clearLastMaintenanceSignal();
        AtomicInteger signalCalls = new AtomicInteger(0);
        AtomicInteger observerCalls = new AtomicInteger(0);
        EveBackendClient.setMaintenanceSignalListener(msg -> signalCalls.incrementAndGet());
        EveBackendClient.setMaintenanceSignalObserver(sig -> observerCalls.incrementAndGet());
        try {
            // 1. Generic HTTP 503 without MAINTENANCE_ACTIVE/MAINTENANCE_MODE code must NOT trigger maintenance
            EveBackendClient generic503Client = new EveBackendClient(
                    "https://eve-backend.anyqueairdrop.workers.dev",
                    (method, url, token, body) -> new EveBackendClient.HttpResponse(
                            503,
                            "{\"success\":false,\"code\":\"SERVICE_UNAVAILABLE\",\"error\":\"Overloaded\"}"));
            try {
                generic503Client.fetchExamsJson("tok");
                fail("Expected BackendException");
            } catch (EveBackendClient.BackendException be) {
                assertFalse("Generic 503 must not set maintenanceMode", be.maintenanceMode);
                assertEquals(EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, be.kind);
                assertEquals(0, signalCalls.get());
                assertEquals(0, observerCalls.get());
                assertNull(EveBackendClient.getLastMaintenanceSignal());
            }

            // 2. HTTP 502 Cloudflare gateway error must NOT trigger maintenance
            EveBackendClient cloudflare502Client = new EveBackendClient(
                    "https://eve-backend.anyqueairdrop.workers.dev",
                    (method, url, token, body) -> new EveBackendClient.HttpResponse(502, "<html>Bad Gateway</html>"));
            try {
                cloudflare502Client.fetchExamsJson("tok");
                fail("Expected BackendException");
            } catch (EveBackendClient.BackendException be) {
                assertFalse(be.maintenanceMode);
                assertEquals(0, signalCalls.get());
                assertEquals(0, observerCalls.get());
            }

            // 3. Strict 503 with code="MAINTENANCE_ACTIVE" MUST populate signal metadata and trigger listener
            final long serverNow = 1_780_000_000_000L;
            final long endAt = serverNow + 900_000L;
            EveBackendClient strictMaintClient = new EveBackendClient(
                    "https://eve-backend.anyqueairdrop.workers.dev",
                    (method, url, token, body) -> new EveBackendClient.HttpResponse(
                            503,
                            "{\"success\":false,\"code\":\"MAINTENANCE_ACTIVE\",\"error\":\"Upgrading\","
                                    + "\"maintenanceMessage\":\"Scheduled DB upgrade\",\"eta\":\"15 mins\","
                                    + "\"endAt\":" + endAt + ",\"serverNow\":" + serverNow
                                    + ",\"maintenanceTimerStyle\":\"digital_units\"}"));
            try {
                strictMaintClient.fetchExamsJson("tok");
                fail("Expected BackendException");
            } catch (EveBackendClient.BackendException be) {
                assertTrue(be.maintenanceMode);
                assertEquals(EveBackendClient.ErrorKind.MAINTENANCE_MODE, be.kind);
                assertEquals(1, signalCalls.get());
                assertEquals(1, observerCalls.get());
                EveBackendClient.MaintenanceSignal signal = EveBackendClient.getLastMaintenanceSignal();
                assertNotNull(signal);
                assertEquals("Scheduled DB upgrade", signal.message);
                assertEquals("15 mins", signal.eta);
                assertEquals(endAt, signal.endAt);
                assertEquals(serverNow, signal.serverNow);
                assertEquals("digital_units", signal.maintenanceTimerStyle);

                EveBackendClient.AppConfigResult prev = new EveBackendClient.AppConfigResult(
                        false, "", 2, "draft", "EVE", "", "", "", "gemini", "", "");
                EveBackendClient.AppConfigResult merged = EveBackendClient.AppConfigResult.withMaintenanceSignal(prev, signal);
                assertTrue(merged.maintenanceMode);
                assertEquals(2, merged.minSupportedVersionCode);
                assertEquals(endAt, merged.maintenanceEndAt);
                assertEquals(serverNow, merged.serverTime);
                assertEquals("digital_units", merged.maintenanceTimerStyle);
            }
            assertEquals("Synthetic maintenance signal must not mutate repository cachedAppConfig",
                    prevRepoCfg, EveExamRepository.getInstance().getCachedAppConfig());
        } finally {
            observerField.set(null, prevObserver);
            listenerField.set(null, prevListener);
            lastSignalField.set(null, prevLastSignal);
        }
    }

    @Test
    public void maintenanceCountdown_expiryJitterBoundedAndExpiredCacheBypassed() {
        for (int seed = 0; seed < 40; seed++) {
            long jitter = EveMaintenanceFragment.computeExpiryRecheckJitterMs(new Random(seed));
            assertTrue("Jitter must be >= 0ms", jitter >= 0L);
            assertTrue("Jitter must be <= 10000ms", jitter <= 10_000L);
        }
        assertEquals(0L, EveMaintenanceFragment.computeExpiryRecheckJitterMs(null));

        long pastEnd = 1_700_000_000_000L;
        EveBackendClient.AppConfigResult expiredCached = new EveBackendClient.AppConfigResult(
                true, "Maint", "Soon", pastEnd - 60_000L, pastEnd, "info", true,
                1, 1, "", "", "draft", "Ann", "", "", "", "", "gemini", "",
                EveExamModels.LeaderboardTheme.EMPTY, "", "", pastEnd + 1_000L, "minimal_bold");
        assertTrue(EveExamRepository.isCachedMaintenanceExpired(expiredCached));

        long futureEnd = pastEnd + 600_000L;
        EveBackendClient.AppConfigResult activeCached = new EveBackendClient.AppConfigResult(
                true, "Maint", "10m", pastEnd - 60_000L, futureEnd, "info", true,
                1, 1, "", "", "draft", "Ann", "", "", "", "", "gemini", "",
                EveExamModels.LeaderboardTheme.EMPTY, "", "", pastEnd, "minimal_bold");
        assertFalse(EveExamRepository.isCachedMaintenanceExpired(activeCached));
    }

    @Test
    public void activeTestPlayer_protectsAttemptFromMaintenanceOverlayUntilFinished() throws Exception {
        Bundle args = new Bundle();
        args.putString("exam_id", "ssc-cgl");
        args.putString("test_id", "t-1");
        EveTestPlayerFragment player = new EveTestPlayerFragment(args);
        assertFalse("Empty/unstarted player must not block maintenance", EveMaintenanceFragment.isMaintenanceBlockedByActiveTest(player));

        // Inject loaded question + set active instance via private fields to simulate in-flight test
        Field qsField = EveTestPlayerFragment.class.getDeclaredField("allQuestions");
        qsField.setAccessible(true);
        qsField.set(player, Collections.singletonList(
                new EveExamModels.TestQuestion(
                        "q-1", "ssc-cgl", 1, "Q?", "Q?",
                        "A", "B", "C", "D", "", "", "", "", "Math")));

        Field activeField = EveTestPlayerFragment.class.getDeclaredField("activePlayerInstance");
        activeField.setAccessible(true);
        activeField.set(null, player);
        try {
            assertTrue("Active in-flight player must block maintenance overlay",
                    EveMaintenanceFragment.isMaintenanceBlockedByActiveTest(player));
            assertTrue(EveTestPlayerFragment.hasActiveAttemptInProgress());

            Field finishedField = EveTestPlayerFragment.class.getDeclaredField("finishedAttempt");
            finishedField.setAccessible(true);
            finishedField.setBoolean(player, true);
            assertFalse("Finished test must release maintenance block immediately",
                    EveMaintenanceFragment.isMaintenanceBlockedByActiveTest(player));
        } finally {
            activeField.set(null, null);
        }
    }

    @Test
    public void adminDashboard_actionRequiredStripAndElapsedTitleWorkCorrectly() throws Exception {
        long now = System.currentTimeMillis();
        long twoHours14mAgo = now - ((2L * 60L + 14L) * 60_000L);
        assertEquals("Maintenance ON \u00B7 2h 14m",
                EveAdminControlCenterActivity.formatMaintenanceActiveTitle(twoHours14mAgo, now));
        assertEquals("Maintenance ON",
                EveAdminControlCenterActivity.formatMaintenanceActiveTitle(0L, now));

        Context context = ApplicationProvider.getApplicationContext();
        EveAdminControlCenterActivity activity = new EveAdminControlCenterActivity();
        try {
            activity.createSimpleActionBar(context);
            assertNotNull(activity.createView(context));

            EveAdminModels.DashboardSnapshot alertSnap = EveAdminModels.DashboardSnapshot.fromDashboardJson(new JSONObject()
                    .put("adminProfile", new JSONObject()
                            .put("email", "owner@example.com")
                            .put("isOwner", true)
                            .put("customTitle", "Owner"))
                    .put("metrics", new JSONObject()
                            .put("totalExams", 5)
                            .put("publishedExams", 4)
                            .put("totalTests", 4)
                            .put("liveTests", 2)
                            .put("pendingReviewTests", 2)
                            .put("openReportsCount", 3))
                    .put("appStatus", new JSONObject()
                            .put("maintenanceMode", true)
                            .put("maintenanceStartedAt", twoHours14mAgo)
                            .put("maintenanceEndAt", now + 600_000L)
                            .put("minSupportedVersionCode", 2)), 0L);
            assertNotNull(alertSnap);
            assertEquals(2, alertSnap.pendingReviewTests);
            assertEquals(3, alertSnap.openReportsCount);
            assertEquals(twoHours14mAgo, alertSnap.appMaintenanceStartedAt);

            Field snapField = EveAdminControlCenterActivity.class.getDeclaredField("snapshot");
            snapField.setAccessible(true);
            snapField.set(activity, alertSnap);

            Method fillItems = EveAdminControlCenterActivity.class.getDeclaredMethod(
                    "fillItems", ArrayList.class, UniversalAdapter.class);
            fillItems.setAccessible(true);
            ArrayList<UItem> items = new ArrayList<>();
            fillItems.invoke(activity, items, null);

            boolean hasActionHeader = false;
            boolean hasMaintOffAction = false;
            boolean hasPendingReviewAction = false;
            boolean hasOpenReportsAction = false;
            boolean hasMinVersionChip = false;
            for (UItem item : items) {
                String text = item.text != null ? item.text.toString() : "";
                if ("Action Required".equals(text)) hasActionHeader = true;
                if (text.startsWith("Maintenance ON")) hasMaintOffAction = true;
                if (text.contains("Mock Tests Pending")) hasPendingReviewAction = true;
                if (text.contains("Open Reports")) hasOpenReportsAction = true;
                if (text.contains("Min v")) hasMinVersionChip = true;
            }
            assertTrue("Action Required header must appear when alerts exist", hasActionHeader);
            assertTrue("Maintenance ON strip row must appear", hasMaintOffAction);
            assertTrue("Pending review alert must appear", hasPendingReviewAction);
            assertTrue("Open reports alert must appear", hasOpenReportsAction);
            assertFalse("Min v1 chip clutter must not appear on Dashboard", hasMinVersionChip);

            // When no issues exist, Action Required header must disappear completely
            EveAdminModels.DashboardSnapshot quietSnap = EveAdminModels.DashboardSnapshot.fromDashboardJson(new JSONObject()
                    .put("adminProfile", new JSONObject()
                            .put("email", "owner@example.com")
                            .put("isOwner", true)
                            .put("customTitle", "Owner"))
                    .put("metrics", new JSONObject()
                            .put("totalExams", 5)
                            .put("publishedExams", 4)
                            .put("totalTests", 4)
                            .put("liveTests", 4)
                            .put("pendingReviewTests", 0)
                            .put("openReportsCount", 0))
                    .put("appStatus", new JSONObject()
                            .put("maintenanceMode", false)
                            .put("maintenanceStartedAt", 0L)
                            .put("maintenanceEndAt", 0L)
                            .put("minSupportedVersionCode", 1)), 0L);
            assertNotNull(quietSnap);
            snapField.set(activity, quietSnap);
            ArrayList<UItem> quietItems = new ArrayList<>();
            fillItems.invoke(activity, quietItems, null);
            for (UItem item : quietItems) {
                String text = item.text != null ? item.text.toString() : "";
                assertFalse("Action Required header must stay hidden when healthy", "Action Required".equals(text));
            }
        } finally {
            activity.onFragmentDestroy();
        }
    }

    @Test
    public void configHubAndMaintenanceSubScreen_matchPack1CleanLayout() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        long futureEnd = System.currentTimeMillis() + 900_000L;
        EveAdminModels.AppConfigModel cfg = EveAdminModels.AppConfigModel.fromJson(new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceEndAt", futureEnd)
                .put("minSupportedVersionCode", 3)
                .put("defaultPublishMode", "live")
                .put("officialTelegramSupportUsername", "eve_support"));

        EveAdminMaintenanceConfigFragment hub = new EveAdminMaintenanceConfigFragment(cfg, null);
        try {
            hub.createSimpleActionBar(context);
            assertNotNull(hub.createView(context));
            Method fillHub = EveAdminMaintenanceConfigFragment.class.getDeclaredMethod(
                    "fillItems", ArrayList.class, UniversalAdapter.class);
            fillHub.setAccessible(true);
            ArrayList<UItem> hubItems = new ArrayList<>();
            fillHub.invoke(hub, hubItems, null);

            List<String> titles = new ArrayList<>();
            for (UItem item : hubItems) {
                if (item != null && item.text != null) {
                    titles.add(item.text.toString());
                }
            }
            assertTrue(titles.contains("Maintenance"));
            assertTrue(titles.contains("Exam Publishing"));
            assertTrue(titles.contains("Telegram Links"));
            assertTrue(titles.contains("About"));
            assertTrue(titles.contains("Advanced"));
            assertTrue(titles.contains("App Updates"));
            assertFalse("Change History must be removed from Hub UI", titles.contains("Change History"));
            for (String t : titles) {
                assertFalse("Hub must not show Min v chip clutter", t.contains("Min v3"));
            }
        } finally {
            hub.onFragmentDestroy();
        }

        EveAdminConfigSubScreens.MaintenanceSubFragment maintSub =
                new EveAdminConfigSubScreens.MaintenanceSubFragment(cfg, null);
        try {
            maintSub.createSimpleActionBar(context);
            View root = maintSub.createView(context);
            assertNotNull(root);
            Method fillMaint = EveAdminConfigSubScreens.MaintenanceSubFragment.class.getDeclaredMethod(
                    "fillItems", ArrayList.class, UniversalAdapter.class);
            fillMaint.setAccessible(true);
            ArrayList<UItem> maintItems = new ArrayList<>();
            fillMaint.invoke(maintSub, maintItems, null);

            boolean hasAutoEndsIndicator = false;
            for (UItem item : maintItems) {
                String t = item.text != null ? item.text.toString() : "";
                String s = item.subtext != null ? item.subtext.toString() : "";
                assertFalse("Notice Tone must be removed", t.contains("Notice Tone"));
                assertFalse("Static Photo Fallback must be removed", t.contains("Static Photo"));
                if (s.contains("Auto-ends at ")) {
                    hasAutoEndsIndicator = true;
                }
            }
            assertTrue("Future ETA must show 'Auto-ends at <time>' indicator", hasAutoEndsIndicator);

            // Verify bilingual quick reason chips exist and +2h chip is removed inside rendered views
            List<String> chipTexts = new ArrayList<>();
            collectTextViews(root, chipTexts);
            for (UItem item : maintItems) {
                if (item != null && item.view != null) {
                    collectTextViews(item.view, chipTexts);
                }
            }
            assertTrue("Server Upgrade quick preset must exist", chipTexts.contains("Server Upgrade"));
            assertTrue("Database Maintenance quick preset must exist", chipTexts.contains("Database Maintenance"));
            assertTrue("Quick Bug Fix quick preset must exist", chipTexts.contains("Quick Bug Fix"));
            assertTrue("+15m preset chip must exist", chipTexts.contains("+15m"));
            assertFalse("+2h preset chip must be removed", chipTexts.contains("+2h"));
        } finally {
            maintSub.onFragmentDestroy();
        }

        EveBackendClient.AuthMeResponse meAdmin = new EveBackendClient.AuthMeResponse(
                "u2", "admin@example.com", "Admin", true, true, false);
        assertTrue(meAdmin.isAdmin);
        assertFalse(meAdmin.isOwner);
        assertEquals(
                "Access denied \u2014 Admin or Owner account required",
                EveHiddenAdminPortalFragment.ACCESS_DENIED_MESSAGE);
        EveUserProfile revokedStudent = new EveUserProfile(
                "u1", "EVE01", "Revoked", "revoked@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 1L, 1L, true);
        assertFalse("Revoked non-admin profile must fail admin gate", EveAdminConfig.isServerAdminProfile(revokedStudent));
        EveUserProfile verifiedAdmin = new EveUserProfile(
                "u2", "EVE02", "Admin", "admin@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, "admin", "General", "", 1L, 1L, 1L, true);
        assertTrue("Verified admin profile must pass admin gate", EveAdminConfig.isServerAdminProfile(verifiedAdmin));
        assertFalse(EveAdminConfig.isAdminAvailable());
    }

    private static void collectTextViews(View v, List<String> out) {
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null) {
                out.add(cs.toString());
            }
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectTextViews(vg.getChildAt(i), out);
            }
        }
    }
}
