package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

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
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Regression suite for Prompt 2 Android Admin RBAC fail-closed loading,
 * authoritative exam aggregates, EveAdminConfig.isOwner semantics, granular
 * screen gating, HTTP 403 UI handling, lifecycle safety, and dry-run order cleanup.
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
public class EveAdminRbacHardeningTest {

    @Before
    public void setUp() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }

                @Override
                protected org.telegram.messenger.ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new org.telegram.messenger.ILocationServiceProvider() {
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
                        @Override public void getLastLocation(androidx.core.util.Consumer<android.location.Location> callback) {}
                        @Override public void requestLocationUpdates(ILocationRequest request, ILocationListener locationListener) {}
                        @Override public void removeLocationUpdates(ILocationListener locationListener) {}
                        @Override public void checkLocationSettings(ILocationRequest request, androidx.core.util.Consumer<Integer> callback) {}
                    };
                }
            };
        }
    }

    @After
    public void tearDown() {
        EveAdminRepository.getInstance().clearOnSignOut();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private interface SessionScopedWork {
        void run() throws Exception;
    }

    private void withSignedInAdminSession(EveUserProfile userProfile, EveAdminModels.DashboardSnapshot cachedSnapshot, SessionScopedWork work) throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAuthManager auth = EveAuthManager.getInstance();
        Field cachedProfileField = EveAuthManager.class.getDeclaredField("cachedProfile");
        cachedProfileField.setAccessible(true);
        Field initializedField = EveAuthManager.class.getDeclaredField("initialized");
        initializedField.setAccessible(true);
        Field cachedLoadedField = EveAuthManager.class.getDeclaredField("cachedProfileLoaded");
        cachedLoadedField.setAccessible(true);
        Field accountCacheField = EveAuthManager.class.getDeclaredField("accountProfileCache");
        accountCacheField.setAccessible(true);

        EveUserProfile prevProfile = (EveUserProfile) cachedProfileField.get(auth);
        boolean prevInitialized = initializedField.getBoolean(auth);
        boolean prevCachedLoaded = cachedLoadedField.getBoolean(auth);
        @SuppressWarnings("unchecked")
        Map<String, EveUserProfile> accountCache = (Map<String, EveUserProfile>) accountCacheField.get(auth);

        EveAdminRepository repo = EveAdminRepository.getInstance();
        repo.clearOnSignOut();
        Field coreField = EveAdminRepository.class.getDeclaredField("core");
        coreField.setAccessible(true);
        EveAdminRepoCore core = (EveAdminRepoCore) coreField.get(repo);
        Field snapshotField = EveAdminRepoCore.class.getDeclaredField("cachedSnapshot");
        snapshotField.setAccessible(true);
        Field snapshotAtField = EveAdminRepoCore.class.getDeclaredField("cachedSnapshotAtMs");
        snapshotAtField.setAccessible(true);
        Object prevSnapshot = snapshotField.get(core);
        long prevSnapshotAt = snapshotAtField.getLong(core);

        int prevSelected = UserConfig.selectedAccount;
        UserConfig uc = UserConfig.getInstance(0);
        TLRPC.TL_user tgUser = new TLRPC.TL_user();
        tgUser.id = 770022L;
        tgUser.first_name = userProfile != null ? userProfile.displayName : "Admin";
        String accountKey = "tg_770022";
        try {
            UserConfig.selectedAccount = 0;
            uc.setCurrentUser(tgUser);
            if (userProfile != null) {
                EveTelegramSessionManager.getInstance().bindEmailToAccountIfReal(0, userProfile.email);
                context.getSharedPreferences("eve_auth_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("account_profile_json_" + accountKey, userProfile.toJson().toString())
                        .commit();
                accountCache.put(accountKey, userProfile);
            }
            initializedField.setBoolean(auth, false);
            cachedLoadedField.setBoolean(auth, true);
            cachedProfileField.set(auth, userProfile);
            snapshotField.set(core, cachedSnapshot);
            snapshotAtField.setLong(core, cachedSnapshot != null ? System.currentTimeMillis() : 0L);
            work.run();
        } finally {
            snapshotField.set(core, prevSnapshot);
            snapshotAtField.setLong(core, prevSnapshotAt);
            EveTelegramSessionManager.getInstance().clearBoundEmailForAccount(0);
            context.getSharedPreferences("eve_auth_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .remove("account_profile_json_" + accountKey)
                    .commit();
            accountCache.remove(accountKey);
            initializedField.setBoolean(auth, prevInitialized);
            cachedLoadedField.setBoolean(auth, prevCachedLoaded);
            cachedProfileField.set(auth, prevProfile);
            UserConfig.selectedAccount = prevSelected;
            uc.clearConfig();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object getField(Object target, String name) throws Exception {
        return findField(target.getClass(), name).get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        findField(target.getClass(), name).set(target, value);
    }

    @Test
    public void controlCenter_failClosedWithoutSnapshot_scopesSummary_andUsesSqlPublishedExams() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminControlCenterActivity hub = new EveAdminControlCenterActivity();
        hub.createSimpleActionBar(context);
        hub.createView(context);
        Method fillItems = EveAdminControlCenterActivity.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillItems.setAccessible(true);

        // 1. Loading & no snapshot -> only FlickerLoadingView skeletons, zero modules
        setField(hub, "snapshot", null);
        setField(hub, "loading", true);
        setField(hub, "loadError", "");
        ArrayList<UItem> loadingItems = new ArrayList<>();
        fillItems.invoke(hub, loadingItems, null);
        assertTrue(loadingItems.stream().anyMatch(u -> u.viewType == FlickerLoadingView.DIALOG_CELL_TYPE));
        assertFalse(loadingItems.stream().anyMatch(u -> u.id >= 1101 && u.id < 2000));

        // 2. Load error & no snapshot -> retry row shown, zero admin modules rendered
        setField(hub, "loading", false);
        setField(hub, "loadError", "HTTP 403 Forbidden");
        setField(hub, "lastHttpStatus", 403);
        ArrayList<UItem> errorItems = new ArrayList<>();
        fillItems.invoke(hub, errorItems, null);
        assertTrue("Retry action must be visible on error", errorItems.stream().anyMatch(u -> u.id == 1001));
        assertFalse("Modules must stay hidden on load failure", errorItems.stream().anyMatch(u -> u.id >= 1101 && u.id < 2000));

        // 3. Unknown module search access is fail-closed (false)
        Method hasSearchAccess = EveAdminControlCenterActivity.class.getDeclaredMethod(
                "hasModuleSearchAccess", int.class, EveAdminModels.AdminProfile.class);
        hasSearchAccess.setAccessible(true);
        EveAdminModels.AdminProfile owner = new EveAdminModels.AdminProfile(
                "owner@example.com", true, "Owner", Collections.emptySet());
        assertFalse((Boolean) hasSearchAccess.invoke(null, 999999, owner));
        assertTrue((Boolean) hasSearchAccess.invoke(null, 1101, owner));

        // 4. Authoritative SQL publishedExams used directly (ignores capped 100-item snapshot.exams list)
        List<EveAdminModels.AdminExamItem> smallExamSample = Arrays.asList(
                new EveAdminModels.AdminExamItem("ex-1", "Sample 1", "SSC", 60, 100, "M1", "0", "live", ""),
                new EveAdminModels.AdminExamItem("ex-2", "Sample 2", "SSC", 60, 100, "M1", "0", "paused", "")
        );
        EveAdminModels.DashboardSnapshot largeCatalogSnapshot = new EveAdminModels.DashboardSnapshot(
                owner, 1200, 30, 180, 142, 20, 10, 8,
                300, 260, 40, 500, 490, 10, 8, 1990L, 1, 8, 0, 72.5,
                smallExamSample, Collections.emptyList(), Collections.emptyList(),
                false, false, Collections.emptyList(), 1700000000000L, 15L);
        assertEquals(142, EveAdminControlCenterActivity.resolveActiveExamsCount(largeCatalogSnapshot));
        assertEquals(10, largeCatalogSnapshot.pausedExams);
        assertEquals(8, largeCatalogSnapshot.archivedExams);

        JSONObject roundTrip = largeCatalogSnapshot.toCacheJson();
        EveAdminModels.DashboardSnapshot parsed = EveAdminModels.DashboardSnapshot.fromDashboardJson(roundTrip, 0L);
        assertNotNull(parsed);
        assertEquals(142, parsed.publishedExams);
        assertEquals(10, parsed.pausedExams);
        assertEquals(8, parsed.archivedExams);

        setField(hub, "loadError", "");
        setField(hub, "lastHttpStatus", 200);
        setField(hub, "snapshot", largeCatalogSnapshot);
        ArrayList<UItem> ownerItems = new ArrayList<>();
        fillItems.invoke(hub, ownerItems, null);
        UItem examsRow = ownerItems.stream().filter(u -> u.id == 1101).findFirst().orElse(null);
        assertNotNull(examsRow);
        assertTrue("Exams subtitle must use SQL aggregate publishedExams (142), not sample count",
                examsRow.subtext != null && examsRow.subtext.toString().startsWith("142 active"));

        // 5. Role-scoped summary: analytics-only sees Students, not Exams; syllabus-only sees Exams, not Students
        assertEquals("ana@eve.app • 1200 Students",
                EveAdminControlCenterActivity.buildCompactSummary("ana@eve.app", largeCatalogSnapshot, false, true));
        assertEquals("syl@eve.app • 180 Exams",
                EveAdminControlCenterActivity.buildCompactSummary("syl@eve.app", largeCatalogSnapshot, true, false));
        hub.onFragmentDestroy();
    }

    @Test
    public void adminConfig_isOwner_strictlyRequiresOwnerFlag_whileKeepingAdminAccess() throws Exception {
        EveUserProfile owner = new EveUserProfile(
                "o1", "EV-1", "Owner", "owner@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, true, "own", "General", "", "", "", 1L, 1L, 1L, true);
        EveUserProfile regularAdmin = new EveUserProfile(
                "a1", "EV-2", "CoAdmin", "admin@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, false, "adm", "General", "", "", "", 1L, 1L, 1L, true);
        EveUserProfile student = new EveUserProfile(
                "s1", "EV-3", "Student", "student@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, false, false, "stu", "General", "", "", "", 1L, 1L, 1L, true);

        assertTrue(EveAdminConfig.isOwner(owner));
        assertFalse("Regular sub-admin must NOT satisfy EveAdminConfig.isOwner()", EveAdminConfig.isOwner(regularAdmin));
        assertFalse(EveAdminConfig.isOwner(student));
        assertFalse(EveAdminConfig.isOwner(null));

        // When snapshot has not arrived yet, regular sub-admin must fail closed for cached right checks,
        // while still retaining hasEvePremiumAccess() via isAdminAvailable().
        withSignedInAdminSession(regularAdmin, null, () -> {
            assertTrue(EveAdminConfig.isAdminAvailable());
            assertTrue(EveAdminConfig.hasEvePremiumAccess());
            assertFalse(EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS));
        });
    }

    @Test
    public void examsAndBroadcasts_andHealthScreens_enforceGranularRights_and403States() throws Exception {
        EveAdminModels.AdminProfile syllabusOnly = new EveAdminModels.AdminProfile(
                "syl@example.com", false, "Syllabus", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_SYLLABUS)));
        EveAdminModels.AdminProfile questionsOnly = new EveAdminModels.AdminProfile(
                "q@example.com", false, "Questions", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_QUESTIONS)));
        EveAdminModels.AdminProfile genTestsOnly = new EveAdminModels.AdminProfile(
                "gt@example.com", false, "Tests", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)));
        EveAdminModels.AdminProfile configOnly = new EveAdminModels.AdminProfile(
                "cfg@example.com", false, "Config", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_CONFIG)));
        EveAdminModels.AdminProfile moderatorOnly = new EveAdminModels.AdminProfile(
                "mod@example.com", false, "Moderator", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MODERATE_FEEDBACK)));
        EveAdminModels.AdminProfile broadcastsOnly = new EveAdminModels.AdminProfile(
                "bc@example.com", false, "Announcer", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_SEND_BROADCASTS)));

        // Exams permission helpers
        assertFalse(EveAdminExamsFragment.canManageExamsCatalog(syllabusOnly));
        assertTrue(EveAdminExamsFragment.canAccessTopics(syllabusOnly));
        assertTrue(EveAdminExamsFragment.canAccessTopics(questionsOnly));
        assertTrue(EveAdminExamsFragment.canAccessTopics(genTestsOnly));
        assertTrue(EveAdminExamsFragment.canAccessFreshness(questionsOnly));
        assertFalse(EveAdminExamsFragment.canAccessFreshness(syllabusOnly));
        assertTrue(EveAdminExamsFragment.canAccessGeneratedTests(genTestsOnly));
        assertFalse(EveAdminExamsFragment.canAccessGeneratedTests(syllabusOnly));

        // Broadcasts vs Quizzes helpers
        assertFalse(EveAdminBroadcastsFragment.canSendBroadcasts(moderatorOnly));
        assertTrue(EveAdminBroadcastsFragment.canModerateQuizzes(moderatorOnly));
        assertTrue(EveAdminBroadcastsFragment.canSendBroadcasts(broadcastsOnly));
        assertTrue(EveAdminBroadcastsFragment.canModerateQuizzes(broadcastsOnly));

        // Fragment UI checks with signed-in cached snapshot
        EveUserProfile modUser = new EveUserProfile(
                "m1", "EV-M1", "Moderator", "mod@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, false, "mod", "General", "", "", "", 1L, 1L, 1L, true);
        EveAdminModels.DashboardSnapshot modSnapshot = new EveAdminModels.DashboardSnapshot(
                moderatorOnly, 10, 1, 1, 1, 0, 1, 1, 0, 1, 1, 0, 0, 0L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());

        Context context = ApplicationProvider.getApplicationContext();
        withSignedInAdminSession(modUser, modSnapshot, () -> {
            EveAdminBroadcastsFragment bcFrag = new EveAdminBroadcastsFragment();
            setField(bcFrag, "simpleActionBar", bcFrag.createSimpleActionBar(context));
            bcFrag.createView(context);
            setField(bcFrag, "loading", false);
            Method fillBc = EveAdminBroadcastsFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
            fillBc.setAccessible(true);
            ArrayList<UItem> bcItems = new ArrayList<>();
            fillBc.invoke(bcFrag, bcItems, null);
            assertEquals("Announcements", bcFrag.getSimpleActionBar().getTitle());
            assertNull("Simplified Announcements must remove top search/add menu",
                    bcFrag.getSimpleActionBar().getMenu());
            assertFalse("Moderator without send_broadcasts must not see New Quiz (104)", bcItems.stream().anyMatch(u -> u.id == 104));
            assertFalse("Moderator without send_broadcasts must not see channel editor (102)", bcItems.stream().anyMatch(u -> u.id == 102));
            bcFrag.onFragmentDestroy();
        });

        EveAdminModels.AdminProfile broadcastsOwner = new EveAdminModels.AdminProfile(
                "owner@example.com", true, "Owner", Collections.emptySet());
        EveUserProfile ownerUser = new EveUserProfile(
                "o1", "EV-O1", "Owner", "owner@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, true, "owner", "General", "", "", "", 1L, 1L, 1L, true);
        EveAdminModels.DashboardSnapshot ownerSnapshot = new EveAdminModels.DashboardSnapshot(
                broadcastsOwner, 10, 1, 1, 1, 0, 1, 1, 0, 1, 1, 0, 0, 0L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        withSignedInAdminSession(ownerUser, ownerSnapshot, () -> {
            EveAdminBroadcastsFragment ownerBcFrag = new EveAdminBroadcastsFragment();
            setField(ownerBcFrag, "simpleActionBar", ownerBcFrag.createSimpleActionBar(context));
            ownerBcFrag.createView(context);
            setField(ownerBcFrag, "loading", false);
            setField(ownerBcFrag, "appConfig", new EveAdminModels.AppConfigModel(
                    1, false, "", "live", "EVE Updates", "", "@eve_official", ""));
            Method fillBc = EveAdminBroadcastsFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
            fillBc.setAccessible(true);
            ArrayList<UItem> ownerItems = new ArrayList<>();
            fillBc.invoke(ownerBcFrag, ownerItems, null);
            assertEquals("Announcements", ownerBcFrag.getSimpleActionBar().getTitle());
            assertNull("Simplified Announcements must remove top search/add menu",
                    ownerBcFrag.getSimpleActionBar().getMenu());
            assertTrue("Owner must see Announcement Channel identity (102)", ownerItems.stream().anyMatch(u -> u.id == 102));
            assertTrue("Owner must see Telegram Channel Username editor (106)", ownerItems.stream().anyMatch(u -> u.id == 106));
            assertTrue("Owner must see direct Open in Telegram link (109) when configured", ownerItems.stream().anyMatch(u -> u.id == 109));
            assertEquals("https://t.me/eve_official", EveAdminBroadcastsFragment.buildTelegramChannelUrl("@eve_official"));
            assertEquals("https://t.me/eve_official", EveAdminBroadcastsFragment.buildTelegramChannelUrl("https://t.me/eve_official"));
            assertEquals("https://t.me/+AbCdEf123456", EveAdminBroadcastsFragment.buildTelegramChannelUrl("https://t.me/+AbCdEf123456"));
            assertTrue(EveAdminBroadcastsFragment.isValidTelegramChannelInputOrEmpty("https://t.me/+AbCdEf123456"));
            assertTrue(EveAdminBroadcastsFragment.isValidTelegramChannelInputOrEmpty("@eve_official"));
            assertFalse(EveAdminBroadcastsFragment.isValidTelegramChannelInputOrEmpty("@ab"));
            assertEquals("", EveAdminBroadcastsFragment.buildTelegramChannelUrl(""));
            ownerBcFrag.onFragmentDestroy();
        });

        EveUserProfile sylUser = new EveUserProfile(
                "s2", "EV-S2", "Syllabus", "syl@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, false, "syl", "General", "", "", "", 1L, 1L, 1L, true);
        EveAdminModels.DashboardSnapshot sylSnapshot = new EveAdminModels.DashboardSnapshot(
                syllabusOnly, 10, 1, 1, 1, 0, 1, 1, 0, 1, 1, 0, 0, 0L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        withSignedInAdminSession(sylUser, sylSnapshot, () -> {
            EveAdminExamsFragment examsFrag = new EveAdminExamsFragment();
            examsFrag.createSimpleActionBar(context);
            examsFrag.createView(context);
            assertNull("Syllabus-only admin must NOT see + Add Exam menu button", getField(examsFrag, "addMenuItem"));
            assertNull("Syllabus-only admin must NOT see Reorder sub-item", getField(examsFrag, "reorderSubItem"));
            examsFrag.onFragmentDestroy();
        });

        // Insights fragment hides analytics-gated System Health rows (301/302/304) for config-only admins
        EveAdminInsightsAndSystemFragment cfgInsights = new EveAdminInsightsAndSystemFragment(configOnly);
        cfgInsights.createSimpleActionBar(context);
        cfgInsights.createView(context);
        setField(cfgInsights, "loading", false);
        setField(cfgInsights, "appConfig", new EveAdminModels.AppConfigModel(1, false, "", "draft"));
        Method fillInsights = EveAdminInsightsAndSystemFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillInsights.setAccessible(true);
        ArrayList<UItem> cfgInsightItems = new ArrayList<>();
        fillInsights.invoke(cfgInsights, cfgInsightItems, null);
        assertFalse("Config admin must NOT see retired AI Health Probe (302)", cfgInsightItems.stream().anyMatch(u -> u.id == 302));
        assertFalse("Config admin must NOT see Service Health (301)", cfgInsightItems.stream().anyMatch(u -> u.id == 301));
        cfgInsights.onFragmentDestroy();

        // HTTP 403 UI state distinction
        assertTrue(EveAdminUiChrome.isPermissionDenied(403, "Forbidden"));
        assertTrue(EveAdminUiChrome.isPermissionDenied(400, "Permission denied by policy"));
        assertFalse(EveAdminUiChrome.isPermissionDenied(500, "Database timeout"));

        EveAdminSystemHealthFragment healthFrag = new EveAdminSystemHealthFragment(Collections.emptyList());
        healthFrag.createSimpleActionBar(context);
        healthFrag.createView(context);
        setField(healthFrag, "loading", false);
        setField(healthFrag, "forbidden", true);
        setField(healthFrag, "errorText", "Permission denied");
        Method fillHealth = EveAdminSystemHealthFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillHealth.setAccessible(true);
        ArrayList<UItem> healthItems = new ArrayList<>();
        fillHealth.invoke(healthFrag, healthItems, null);
        UItem retryRow = healthItems.stream().filter(u -> u.id == 101).findFirst().orElse(null);
        assertNotNull(retryRow);
        assertEquals("Permission Required", retryRow.text.toString());
        healthFrag.onFragmentDestroy();
    }

    @Test
    public void studentDetail_runPremiumAction_isLifecycleSafeWhenDestroyed() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminStudentItem student = EveAdminModels.AdminStudentItem.parseList(
                new org.json.JSONArray().put(new JSONObject()
                        .put("id", "stu-life")
                        .put("email", "life@example.com")
                        .put("displayName", "Lifecycle Student")))
                .get(0);
        EveAdminStudentDetailFragment frag = new EveAdminStudentDetailFragment(student, null);
        frag.createSimpleActionBar(context);
        frag.createView(context);
        frag.onFragmentDestroy();

        Method runPremiumAction = EveAdminStudentDetailFragment.class.getDeclaredMethod(
                "runPremiumAction", String.class, EveAdminRepository.TokenWork.class, String.class);
        runPremiumAction.setAccessible(true);

        // Must NOT throw if onError or onSuccess executes after fragment destruction
        runPremiumAction.invoke(frag, "Revoking...",
                (EveAdminRepository.TokenWork) token -> {
                    throw new EveBackendClient.BackendException(
                            500, "/api/admin/premium", "SERVER_ERROR",
                            EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, "Simulated backend error");
                },
                "Revoked");
        runPremiumAction.invoke(frag, "Granting...",
                (EveAdminRepository.TokenWork) token -> {},
                "Granted");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue((Boolean) getField(frag, "destroyed"));
    }

    @Test
    public void clearTestOrders_dryRunPreview_andReconciliationParsing_workCorrectly() throws Exception {
        Map<String, String> recordedBodies = new HashMap<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            recordedBodies.put(method + " " + url, body != null ? body : "");
            if ("POST".equals(method) && url.endsWith("/api/admin/premium/orders/clear-test")) {
                boolean isDryRun = false;
                try {
                    JSONObject req = new JSONObject(body != null ? body : "{}");
                    isDryRun = req.optBoolean("dryRun", false);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                if (isDryRun) {
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"dryRun\":true,\"wouldDeleteCount\":7}}");
                }
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"deletedCount\":7}}");
            }
            if ("GET".equals(method) && url.contains("/api/admin/premium/transactions")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":[{\"orderId\":\"ord_1\",\"userEmail\":\"u@test.com\",\"planName\":\"Pro\",\"amount\":199,\"currency\":\"INR\",\"paymentMethod\":\"UPI\",\"status\":\"PAID\",\"createdAt\":1700000000000}],\"reconciliation\":{\"paid\":42,\"pending\":5,\"stalePending\":2,\"failed\":3,\"expired\":8,\"refunded\":1}}");
            }
            return new EveBackendClient.HttpResponse(200, "{\"success\":true}");
        });

        EveAdminRepository repo = new EveAdminRepository(client);
        int wouldDelete = repo.clearTestOrdersDryRun("admin-jwt");
        assertEquals(7, wouldDelete);
        assertTrue(recordedBodies.get("POST https://eve-backend.anyqueairdrop.workers.dev/api/admin/premium/orders/clear-test")
                .contains("\"dryRun\":true"));
        assertEquals("Delete 7 sandbox/test orders? Real customer UPI/QR orders will not be affected.",
                EveAdminPremiumHubFragment.buildClearTestOrdersConfirmMessage(wouldDelete));

        EveAdminModels.TransactionsResult res = repo.fetchTransactionsWithReconciliation("admin-jwt", 200, "");
        assertEquals(1, res.transactions.size());
        assertEquals(42, res.reconciliation.paid);
        assertEquals(5, res.reconciliation.pending);
        assertEquals(2, res.reconciliation.stalePending);
        assertEquals(3, res.reconciliation.failed);
        assertEquals(8, res.reconciliation.expired);
        assertEquals(1, res.reconciliation.refunded);
        assertEquals("42 paid • 5 pending (2 stale) • 8 expired • 3 failed • 1 refunded",
                EveAdminPremiumHubFragment.buildReconciliationSummary(res.reconciliation));
    }

    @Test
    public void controlCenter_telegramNativeStatusAndModules_preserveConsolidatedRbac() throws Exception {
        EveAdminModels.AdminProfile owner = new EveAdminModels.AdminProfile(
                "owner@eve.app", true, "Owner", Collections.emptySet());
        EveAdminModels.AdminProfile syllabusOnly = new EveAdminModels.AdminProfile(
                "syl@eve.app", false, "Syllabus", Collections.singleton(EveAdminModels.RIGHT_MANAGE_SYLLABUS));
        EveAdminModels.AdminProfile analyticsOnly = new EveAdminModels.AdminProfile(
                "ana@eve.app", false, "Analytics", Collections.singleton(EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS));
        EveAdminModels.AdminProfile premiumOnly = new EveAdminModels.AdminProfile(
                "prem@eve.app", false, "Premium", Collections.singleton(EveAdminModels.RIGHT_MANAGE_PREMIUM));

        EveAdminModels.DashboardSnapshot snap = new EveAdminModels.DashboardSnapshot(
                owner, 540, 21, 50, 38, 12, 0, 0, 40, 35, 2, 5, 100, 95, 12, 9, 1791L, 3, 9, 4, 71.2,
                true, true, System.currentTimeMillis() + 60_000L, 14,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                false, false, Collections.emptyList(), 1700000000000L, 12L);

        assertEquals(2, EveAdminControlCenterActivity.resolvePendingReviewCount(snap));
        assertTrue(EveAdminControlCenterActivity.resolveMaintenanceActive(snap, null, false, System.currentTimeMillis()));
        assertEquals(14, EveAdminControlCenterActivity.resolveMinSupportedVersion(snap, null, false));

        // Verify Telegram-native Control Center drops 2x2 KPI card (1010) & status chip row (1004), renders Smart Action Strip + 12 modules
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminControlCenterActivity hub = new EveAdminControlCenterActivity();
        hub.createSimpleActionBar(context);
        hub.createView(context);
        setField(hub, "loading", false);
        setField(hub, "snapshot", snap);
        Method fillItems = EveAdminControlCenterActivity.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillItems.setAccessible(true);
        ArrayList<UItem> items = new ArrayList<>();
        fillItems.invoke(hub, items, null);
        assertFalse("Custom 2x2 Live Overview KPI card (1010) must be removed", items.stream().anyMatch(u -> u.id == 1010));
        assertFalse("Legacy Min-v status chip row (1004) must be removed", items.stream().anyMatch(u -> u.id == 1004));
        assertTrue("Owner status card (1003) must be rendered", items.stream().anyMatch(u -> u.id == 1003));
        assertTrue("Smart Action Strip must surface Active Maintenance (1005)", items.stream().anyMatch(u -> u.id == 1005));
        assertTrue("Smart Action Strip must surface Pending Review (1006)", items.stream().anyMatch(u -> u.id == 1006));
        assertTrue("Smart Action Strip must surface Open Reports (1007)", items.stream().anyMatch(u -> u.id == 1007));
        long consolidatedCount = items.stream().filter(u -> u.id >= 1101 && u.id < 2000).count();
        assertEquals(12, consolidatedCount); // 11 base modules (incl Maintenance & Config) + 1 Pending Review (pendingReviewTests=2)

        // Role scoping check on consolidated modules
        setField(hub, "snapshot", new EveAdminModels.DashboardSnapshot(
                syllabusOnly, 0, 0, 50, 38, 12, 40, 35, 0, 0, 0, 0, 0, 0L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList()));
        ArrayList<UItem> sylItems = new ArrayList<>();
        fillItems.invoke(hub, sylItems, null);
        assertEquals(1, sylItems.stream().filter(u -> u.id >= 1101 && u.id < 2000).count());
        assertTrue(sylItems.stream().anyMatch(u -> u.id == 1101));

        setField(hub, "snapshot", new EveAdminModels.DashboardSnapshot(
                analyticsOnly, 0, 0, 0, 0, 0, 0, 0, 0, 100, 95, 0, 0, 0L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList()));
        ArrayList<UItem> anaItems = new ArrayList<>();
        fillItems.invoke(hub, anaItems, null);
        assertEquals(2, anaItems.stream().filter(u -> u.id >= 1101 && u.id < 2000).count());

        setField(hub, "snapshot", new EveAdminModels.DashboardSnapshot(
                premiumOnly, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 12, 9, 1791L, 3, 9, 0, 0.0,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList()));
        ArrayList<UItem> premItems = new ArrayList<>();
        fillItems.invoke(hub, premItems, null);
        assertEquals(1, premItems.stream().filter(u -> u.id >= 1101 && u.id < 2000).count());
        assertTrue(premItems.stream().anyMatch(u -> u.id == 1501));
        hub.onFragmentDestroy();
    }

    @Test
    public void roleEdit_permissionMatrixPreview_mapsModulesSensitiveCounts_andUpdatesDynamically() throws Exception {
        EveAdminRoleEditFragment.PermissionAccessSummary emptySummary =
                EveAdminRoleEditFragment.buildPermissionAccessSummary(Collections.emptySet());
        assertEquals(0, emptySummary.moduleCount);
        assertEquals(0, emptySummary.sensitiveCount);
        assertTrue(emptySummary.allowedEntries.isEmpty());
        assertFalse(emptySummary.restrictedEntries.isEmpty());
        assertEquals("Opens 0 modules • 0 sensitive rights", emptySummary.formatPreviewSubtitle());

        EveAdminRoleEditFragment.PermissionAccessSummary syllabusSummary =
                EveAdminRoleEditFragment.buildPermissionAccessSummary(
                        Collections.singleton(EveAdminModels.RIGHT_MANAGE_SYLLABUS));
        assertEquals(1, syllabusSummary.moduleCount);
        assertEquals(0, syllabusSummary.sensitiveCount);
        assertTrue(syllabusSummary.allowedEntries.stream().anyMatch(s -> s.contains("Topics & Syllabus")));
        assertTrue(syllabusSummary.restrictedEntries.stream().anyMatch(s -> s.contains("Create / Edit")));

        Set<String> combo = new HashSet<>(Arrays.asList(
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_PREMIUM,
                EveAdminModels.RIGHT_MANAGE_CONFIG,
                EveAdminModels.RIGHT_MODERATE_FEEDBACK));
        EveAdminRoleEditFragment.PermissionAccessSummary comboSummary =
                EveAdminRoleEditFragment.buildPermissionAccessSummary(combo);
        assertEquals(2, comboSummary.sensitiveCount);
        assertTrue(comboSummary.moduleCount >= 5);
        assertTrue(comboSummary.allowedEntries.stream().anyMatch(s -> s.contains("Exams (Full CRUD")));
        assertTrue(comboSummary.allowedEntries.stream().anyMatch(s -> s.contains("Student Quizzes")));
        assertTrue(comboSummary.allowedEntries.stream().anyMatch(s -> s.contains("Premium")));
        assertTrue(comboSummary.allowedEntries.stream().anyMatch(s -> s.contains("Maintenance")));

        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminMemberItem member = new EveAdminModels.AdminMemberItem(
                "role@eve.app", false, "Syllabus Admin",
                Collections.singleton(EveAdminModels.RIGHT_MANAGE_SYLLABUS));
        EveAdminRoleEditFragment frag = new EveAdminRoleEditFragment(member, null);
        frag.createSimpleActionBar(context);
        frag.createView(context);
        Method fillRole = EveAdminRoleEditFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillRole.setAccessible(true);
        ArrayList<UItem> roleItems = new ArrayList<>();
        fillRole.invoke(frag, roleItems, null);
        UItem previewRow = roleItems.stream().filter(u -> u.id == 205).findFirst().orElse(null);
        assertNotNull("Access Preview row (205) must exist", previewRow);
        assertEquals("Access Preview", previewRow.text.toString());
        assertEquals("Opens 1 module • 0 sensitive rights", previewRow.subtext.toString());

        // Toggle manage_premium on dynamically and verify Access Preview updates
        @SuppressWarnings("unchecked")
        Set<String> selected = (Set<String>) getField(frag, "selectedRights");
        selected.add(EveAdminModels.RIGHT_MANAGE_PREMIUM);
        ArrayList<UItem> updatedItems = new ArrayList<>();
        fillRole.invoke(frag, updatedItems, null);
        UItem updatedPreview = updatedItems.stream().filter(u -> u.id == 205).findFirst().orElse(null);
        assertNotNull(updatedPreview);
        assertEquals("Opens 2 modules • 1 sensitive right", updatedPreview.subtext.toString());
        frag.onFragmentDestroy();
    }

    @Test
    public void systemHealth_deploymentStatusAndUnifiedTimeline_parseFilterAndRender() throws Exception {
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            if ("GET".equals(method) && url.endsWith("/api/admin/system/health")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,"
                        + "\"data\":{\"backend\":{\"status\":\"verified\",\"detail\":\"OK\"},\"database\":{\"status\":\"verified\",\"detail\":\"D1 OK\"}},"
                        + "\"deployment\":{\"workerVersion\":\"v-prod-9\",\"latestMigration\":\"0026_ops.sql\",\"appliedMigrationsCount\":26,\"activeAiModel\":\"gemini-3.8-flash\",\"activeAiThinkingLevel\":\"medium\",\"checkedAt\":1700000000000}}");
            }
            if ("GET".equals(method) && url.contains("/api/admin/system/timeline")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":["
                        + "{\"id\":\"crash:1\",\"category\":\"crash\",\"severity\":\"error\",\"title\":\"NPE in Player\",\"subtitle\":\"Pixel 8\",\"timestamp\":1700000300000,\"actorOrSource\":\"Pixel 8\",\"targetId\":\"sig-1\"},"
                        + "{\"id\":\"genfail:1\",\"category\":\"generation_failure\",\"severity\":\"warning\",\"title\":\"Generation failed • UPSC\",\"subtitle\":\"TIMEOUT\",\"timestamp\":1700000200000,\"actorOrSource\":\"TIMEOUT\",\"targetId\":\"ex-1\"},"
                        + "{\"id\":\"audit:1\",\"category\":\"admin_action\",\"severity\":\"info\",\"title\":\"CONFIG_UPDATED\",\"subtitle\":\"Model switched\",\"timestamp\":1700000100000,\"actorOrSource\":\"owner@eve.app\",\"targetId\":\"app_config\"}"
                        + "]}");
            }
            return new EveBackendClient.HttpResponse(200, "{\"success\":true}");
        });

        EveAdminRepository repo = new EveAdminRepository(client);
        EveAdminModels.SystemHealthBundle bundle = repo.fetchSystemHealthBundle("admin-jwt");
        assertEquals(2, bundle.services.size());
        assertFalse(bundle.services.stream().anyMatch(s -> "deployment".equals(s.name)));
        assertNotNull(bundle.deployment);
        assertEquals("v-prod-9", bundle.deployment.workerVersion);
        assertEquals("0026_ops.sql", bundle.deployment.latestMigration);
        assertEquals(26, bundle.deployment.appliedMigrationsCount);
        assertEquals("gemini-3.8-flash", bundle.deployment.activeAiModel);
        assertEquals("medium", bundle.deployment.activeAiThinkingLevel);

        List<EveAdminModels.OperationTimelineEntry> timeline = repo.fetchOperationsTimeline("admin-jwt", 50, "all");
        assertEquals(3, timeline.size());
        assertEquals(1, EveAdminSystemHealthFragment.filterTimelineEntries(timeline, EveAdminSystemHealthFragment.TIMELINE_CRASH).size());
        assertEquals(1, EveAdminSystemHealthFragment.filterTimelineEntries(timeline, EveAdminSystemHealthFragment.TIMELINE_GEN_FAILURE).size());
        assertEquals(1, EveAdminSystemHealthFragment.filterTimelineEntries(timeline, EveAdminSystemHealthFragment.TIMELINE_ADMIN_ACTION).size());
        assertEquals(3, EveAdminSystemHealthFragment.filterTimelineEntries(timeline, EveAdminSystemHealthFragment.TIMELINE_ALL).size());

        Context context = ApplicationProvider.getApplicationContext();
        EveAdminSystemHealthFragment frag = new EveAdminSystemHealthFragment(bundle.services);
        frag.createSimpleActionBar(context);
        frag.createView(context);
        setField(frag, "loading", false);
        setField(frag, "deploymentStatus", bundle.deployment);
        setField(frag, "timelineEntries", timeline);
        Method fillHealth = EveAdminSystemHealthFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillHealth.setAccessible(true);
        ArrayList<UItem> healthItems = new ArrayList<>();
        fillHealth.invoke(frag, healthItems, null);
        assertTrue("Deployment worker row (301) must render", healthItems.stream().anyMatch(u -> u.id == 301));
        assertTrue("Deployment migration row (302) must render", healthItems.stream().anyMatch(u -> u.id == 302));
        assertFalse("Retired Deployment AI row (303) must stay hidden", healthItems.stream().anyMatch(u -> u.id == 303));
        assertTrue("Timeline rows (2000+) must render", healthItems.stream().anyMatch(u -> u.id >= 2000));
        frag.onFragmentDestroy();
    }

    @Test
    public void examDetail_enforcesRowPermissions_statusConfirm_andPendingReviewFiltering() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        // 1. Status hiding confirmation helper
        assertTrue(EveAdminExamDetailFragment.shouldConfirmStatusHiding("live", "paused"));
        assertTrue(EveAdminExamDetailFragment.shouldConfirmStatusHiding("inherit", "draft"));
        assertTrue(EveAdminExamDetailFragment.shouldConfirmStatusHiding("live", "archived"));
        assertFalse(EveAdminExamDetailFragment.shouldConfirmStatusHiding("paused", "archived"));
        assertFalse(EveAdminExamDetailFragment.shouldConfirmStatusHiding("draft", "live"));
        assertFalse(EveAdminExamDetailFragment.shouldConfirmStatusHiding("live", "live"));

        // 2. Permission-gated row visibility across leaf tabs & parent view
        EveAdminModels.AdminProfile questionsOnly = new EveAdminModels.AdminProfile(
                "q@example.com", false, "Questions", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_QUESTIONS)));
        EveAdminModels.AdminProfile syllabusOnly = new EveAdminModels.AdminProfile(
                "syl@example.com", false, "Syllabus", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_SYLLABUS)));
        EveAdminModels.AdminProfile genTestsOnly = new EveAdminModels.AdminProfile(
                "gt@example.com", false, "Tests", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)));
        EveAdminModels.AdminProfile analyticsOnly = new EveAdminModels.AdminProfile(
                "ana@example.com", false, "Analytics", new HashSet<>(Collections.singletonList(EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)));

        EveAdminModels.AdminExamItem leaf = new EveAdminModels.AdminExamItem(
                "ex-leaf", "SSC CGL Tier 1", "SSC", 60, 100, "Test 1", "0.5", "live", "", "",
                "cgl.pdf", "/api/exams/ex-leaf/syllabus?k=tg%3A101%3ABQAC_cgl&v=1700000000000", "");
        EveAdminModels.AdminGeneratedTestItem pendingTest = new EveAdminModels.AdminGeneratedTestItem(
                "gt-p1", "ex-leaf", "SSC CGL Tier 1", "Test 1", "Mock 1", "draft", 100, 1000L, "");
        EveAdminModels.AdminGeneratedTestItem otherPendingTest = new EveAdminModels.AdminGeneratedTestItem(
                "gt-p2", "ex-other", "UPSC CSE", "Test 1", "Mock 2", "draft", 100, 2000L, "");
        List<EveAdminModels.AdminGeneratedTestItem> allTests = Arrays.asList(pendingTest, otherPendingTest);

        Method fillDetail = EveAdminExamDetailFragment.class.getDeclaredMethod(
                "fillItems", ArrayList.class, UniversalAdapter.class);
        fillDetail.setAccessible(true);
        Field activeTabF = EveAdminExamDetailFragment.class.getDeclaredField("activeTab");
        activeTabF.setAccessible(true);

        // Questions-only admin
        EveAdminExamDetailFragment qFrag = new EveAdminExamDetailFragment(
                leaf, allTests, null, questionsOnly, EveAdminExamDetailFragment.TAB_TESTS);
        try {
            qFrag.createSimpleActionBar(context);
            qFrag.createView(context);
            ArrayList<UItem> t0 = new ArrayList<>();
            fillDetail.invoke(qFrag, t0, null);
            assertTrue("Questions-only sees Question Bank (102)", t0.stream().anyMatch(u -> u.id == 102));
            assertFalse("Questions-only hides Status row (117)", t0.stream().anyMatch(u -> u.id == 117));
            assertFalse("Questions-only hides Full Mocks (107)", t0.stream().anyMatch(u -> u.id == 107));
            assertFalse("Questions-only hides Pending Review (109)", t0.stream().anyMatch(u -> u.id == 109));
            assertFalse("Questions-only hides Create with Gemini (218)", t0.stream().anyMatch(u -> u.id == 218));

            activeTabF.setInt(qFrag, EveAdminExamDetailFragment.TAB_SYLLABUS);
            ArrayList<UItem> t1 = new ArrayList<>();
            fillDetail.invoke(qFrag, t1, null);
            assertTrue("Questions-only sees Manage Topics (105)", t1.stream().anyMatch(u -> u.id == 105));
            assertFalse("Questions-only hides Syllabus PDF (103)", t1.stream().anyMatch(u -> u.id == 103));
            assertFalse("Questions-only hides Official Syllabus URL (116)", t1.stream().anyMatch(u -> u.id == 116));

            activeTabF.setInt(qFrag, EveAdminExamDetailFragment.TAB_SETTINGS);
            ArrayList<UItem> t2 = new ArrayList<>();
            fillDetail.invoke(qFrag, t2, null);
            assertTrue("Questions-only sees Exam Health (111)", t2.stream().anyMatch(u -> u.id == 111));
            assertTrue("Questions-only sees Question Freshness (106)", t2.stream().anyMatch(u -> u.id == 106));
            assertFalse("Questions-only hides Exam Settings (201)", t2.stream().anyMatch(u -> u.id == 201));
            assertFalse("Questions-only hides AI Generation (202)", t2.stream().anyMatch(u -> u.id == 202));
            assertFalse("Questions-only hides Exam Insights (214)", t2.stream().anyMatch(u -> u.id == 214));
            assertFalse("Questions-only hides Appearance Avatar (95)", t2.stream().anyMatch(u -> u.id == 95));
        } finally {
            qFrag.onFragmentDestroy();
        }

        // Syllabus-only admin
        EveAdminExamDetailFragment sylFrag = new EveAdminExamDetailFragment(leaf, allTests, null, syllabusOnly);
        try {
            sylFrag.createSimpleActionBar(context);
            sylFrag.createView(context);
            activeTabF.setInt(sylFrag, EveAdminExamDetailFragment.TAB_SYLLABUS);
            ArrayList<UItem> t1 = new ArrayList<>();
            fillDetail.invoke(sylFrag, t1, null);
            assertTrue("Syllabus-only sees Syllabus PDF (103)", t1.stream().anyMatch(u -> u.id == 103));
            assertTrue("Syllabus-only sees Ingest PDF Text (114)", t1.stream().anyMatch(u -> u.id == 114));
            assertTrue("Syllabus-only sees Manage Topics (105)", t1.stream().anyMatch(u -> u.id == 105));
            assertFalse("Syllabus-only hides Official Syllabus URL (116)", t1.stream().anyMatch(u -> u.id == 116));
            assertFalse("Syllabus-only hides Syllabus Outline (113)", t1.stream().anyMatch(u -> u.id == 113));
        } finally {
            sylFrag.onFragmentDestroy();
        }

        // Generated-tests-only admin
        EveAdminExamDetailFragment gtFrag = new EveAdminExamDetailFragment(
                leaf, allTests, null, genTestsOnly, EveAdminExamDetailFragment.TAB_TESTS);
        try {
            gtFrag.createSimpleActionBar(context);
            gtFrag.createView(context);
            ArrayList<UItem> t0 = new ArrayList<>();
            fillDetail.invoke(gtFrag, t0, null);
            assertTrue("GenTests-only sees Pending Review (109)", t0.stream().anyMatch(u -> u.id == 109));
            assertTrue("GenTests-only sees Full Mocks (107)", t0.stream().anyMatch(u -> u.id == 107));
            assertTrue("GenTests-only sees Create with Gemini (218)", t0.stream().anyMatch(u -> u.id == 218));
            assertFalse("GenTests-only hides Question Bank (102)", t0.stream().anyMatch(u -> u.id == 102));
            assertFalse("GenTests-only hides Status row (117)", t0.stream().anyMatch(u -> u.id == 117));
        } finally {
            gtFrag.onFragmentDestroy();
        }

        // Analytics-only admin on Parent container
        EveAdminModels.AdminExamItem parent = new EveAdminModels.AdminExamItem(
                "p-ana", "Parent", "SSC", 60, 100, "T1", "0", "live", "");
        EveAdminModels.AdminExamItem childDraft = new EveAdminModels.AdminExamItem(
                "c-ana", "Child", "SSC", 60, 100, "T1", "0", "draft", "", "p-ana", "", "", "");
        EveAdminExamDetailFragment anaParent = new EveAdminExamDetailFragment(parent, allTests, null, analyticsOnly);
        try {
            anaParent.createSimpleActionBar(context);
            anaParent.createView(context);
            setField(anaParent, "allExams", Arrays.asList(parent, childDraft));
            ArrayList<UItem> pItems = new ArrayList<>();
            fillDetail.invoke(anaParent, pItems, null);
            assertTrue("Analytics-only sees Exam Insights (214)", pItems.stream().anyMatch(u -> u.id == 214));
            assertFalse("Analytics-only hides Status (117)", pItems.stream().anyMatch(u -> u.id == 117));
            assertFalse("Analytics-only hides Add Sub-Exam (350)", pItems.stream().anyMatch(u -> u.id == 350));
            assertFalse("Analytics-only hides Exam Settings (201)", pItems.stream().anyMatch(u -> u.id == 201));
        } finally {
            anaParent.onFragmentDestroy();
        }

        // 3. Exam-scoped Pending Review filtering in EveAdminGeneratedTestsReviewFragment
        List<EveAdminModels.FailedGenerationItem> failures = Arrays.asList(
                new EveAdminModels.FailedGenerationItem("f1", "ex-leaf", "SSC CGL Tier 1", "Timeout", "mcp", 100, 1000L),
                new EveAdminModels.FailedGenerationItem("f2", "ex-other", "UPSC CSE", "Parse err", "mcp", 100, 2000L));
        assertEquals(1, EveAdminGeneratedTestsReviewFragment.filterTestsForExamScope(allTests, "ex-leaf").size());
        assertEquals(2, EveAdminGeneratedTestsReviewFragment.filterTestsForExamScope(allTests, null).size());
        assertEquals(1, EveAdminGeneratedTestsReviewFragment.filterFailuresForExamScope(failures, "ex-leaf").size());

        EveAdminRepository.ExamsCatalogData catalogData =
                new EveAdminRepository.ExamsCatalogData(Arrays.asList(leaf), allTests);
        EveAdminGeneratedTestsReviewFragment scopedReview = new EveAdminGeneratedTestsReviewFragment(
                EveAdminGeneratedTestsReviewFragment.TAB_PENDING, "ex-leaf", "SSC CGL Tier 1");
        try {
            scopedReview.createSimpleActionBar(context);
            scopedReview.createView(context);
            Method ingest = EveAdminGeneratedTestsReviewFragment.class.getDeclaredMethod(
                    "ingestData", EveAdminRepository.ExamsCatalogData.class, List.class);
            ingest.setAccessible(true);
            ingest.invoke(scopedReview, catalogData, failures);
            @SuppressWarnings("unchecked")
            List<EveAdminModels.AdminGeneratedTestItem> scopedPending =
                    (List<EveAdminModels.AdminGeneratedTestItem>) getField(scopedReview, "pendingTests");
            @SuppressWarnings("unchecked")
            List<EveAdminModels.FailedGenerationItem> scopedFailures =
                    (List<EveAdminModels.FailedGenerationItem>) getField(scopedReview, "failedEntries");
            assertEquals(1, scopedPending.size());
            assertEquals("ex-leaf", scopedPending.get(0).examId);
            assertEquals(1, scopedFailures.size());
            assertEquals("ex-leaf", scopedFailures.get(0).examId);
        } finally {
            scopedReview.onFragmentDestroy();
        }
    }
}
