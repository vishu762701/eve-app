package org.telegram.ui.eve.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ApplicationProvider;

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

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Independent regression suite for overlapping logout durability, atomic fresh-login
 * persistence with {@code pending_logout_v1_} retirement, rollback guarantees, and
 * cross-account/pending-metadata preservation in {@link EveSecureSessionStore}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        manifest = Config.NONE,
        application = Application.class,
        shadows = {
                org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
                org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
                org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocalization.class,
                org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocationController.class,
                EveSecureSessionStoreTest.ShadowMediaDataControllerNoPromo.class
        }
)
public class EveLogoutDurabilityTest {

    private static final String PREFS_NAME = "eve_auth_session";
    private static final String SCOPE_A = "tg_51001";
    private static final String UID_A = "tg:51001";
    private static final String SCOPE_B = "tg_51002";
    private static final String UID_B = "tg:51002";

    private SharedPreferences prefs;
    private SyntheticKeyProvider keyProvider;

    private static final class SyntheticKeyProvider implements EveSecureSessionStore.KeyProvider {
        @Nullable
        volatile SecretKey key;
        volatile boolean unavailable;

        SyntheticKeyProvider() throws Exception {
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256);
            this.key = gen.generateKey();
        }

        @Override
        @Nullable
        public SecretKey getOrCreateKey() {
            return unavailable ? null : key;
        }

        @Override
        @NonNull
        public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
            if (unavailable) {
                return EveSecureSessionStore.KeyLookupResult.unavailable();
            }
            SecretKey current = key;
            return current != null
                    ? EveSecureSessionStore.KeyLookupResult.found(current)
                    : EveSecureSessionStore.KeyLookupResult.missing();
        }

        @Override
        public void invalidateKey() {
            key = null;
        }
    }

    /**
     * Wraps a {@link SharedPreferences} instance to count commits and selectively fail
     * marker-removal or arbitrary {@code Editor.commit()} calls without mutating backing state.
     */
    private static SharedPreferences wrapPrefs(
            @NonNull SharedPreferences delegate,
            @NonNull AtomicInteger commitCount,
            @NonNull AtomicBoolean failAllCommits,
            @NonNull AtomicBoolean failNextMarkerRemovalCommit,
            @Nullable List<String> markerRemovalsObserved) {
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    if ("edit".equals(method.getName())) {
                        SharedPreferences.Editor realEditor = delegate.edit();
                        AtomicBoolean removesPendingMarker = new AtomicBoolean(false);
                        return Proxy.newProxyInstance(
                                SharedPreferences.Editor.class.getClassLoader(),
                                new Class<?>[]{SharedPreferences.Editor.class},
                                (editorProxy, editorMethod, editorArgs) -> {
                                    String name = editorMethod.getName();
                                    if ("remove".equals(name) && editorArgs != null && editorArgs.length == 1
                                            && editorArgs[0] instanceof String) {
                                        String k = (String) editorArgs[0];
                                        if (k.startsWith(EveSecureSessionStore.KEY_PENDING_LOGOUT_PREFIX)) {
                                            removesPendingMarker.set(true);
                                            if (markerRemovalsObserved != null) {
                                                markerRemovalsObserved.add(k);
                                            }
                                        }
                                    }
                                    if ("commit".equals(name)) {
                                        commitCount.incrementAndGet();
                                        if (failAllCommits.get()) {
                                            return Boolean.FALSE;
                                        }
                                        if (removesPendingMarker.get() && failNextMarkerRemovalCommit.compareAndSet(true, false)) {
                                            return Boolean.FALSE;
                                        }
                                    }
                                    Object res = editorMethod.invoke(realEditor, editorArgs);
                                    return res == realEditor ? editorProxy : res;
                                });
                    }
                    return method.invoke(delegate, args);
                });
    }

    private static void setTelegramAccount(int slot, long userId, @NonNull String firstName) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = userId;
        user.first_name = firstName;
        UserConfig.getInstance(slot).setCurrentUser(user);
        UserConfig.selectedAccount = slot;
    }

    private ApplicationLoader savedLoaderInstance;
    private Context savedAppContext;
    private android.os.Handler savedAppHandler;
    private int savedSelectedAccount;

    @Before
    public void setUp() throws Exception {
        savedLoaderInstance = ApplicationLoader.applicationLoaderInstance;
        savedAppContext = ApplicationLoader.applicationContext;
        savedAppHandler = ApplicationLoader.applicationHandler;
        savedSelectedAccount = UserConfig.selectedAccount;

        Application app = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = app;
        ApplicationLoader.applicationHandler = new android.os.Handler(Looper.getMainLooper());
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
        prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        keyProvider = new SyntheticKeyProvider();
    }

    @After
    public void tearDown() {
        EveAuthManager auth = EveAuthManager.getInstance();
        try {
            auth.drainIoExecutorForTest();
        } catch (Throwable ignored) {
        }
        auth.setSecureSessionStoreForTest(null);
        auth.resetDeviceAdminScanForTest();
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            String scope = EveAuthManager.resolveAccountScopeKey(i);
            auth.evictMemoryStateForTest(scope);
            UserConfig.getInstance(i).clearConfig();
        }
        UserConfig.selectedAccount = savedSelectedAccount;
        if (prefs != null) {
            prefs.edit().clear().commit();
        }
        ApplicationLoader.applicationLoaderInstance = savedLoaderInstance;
        ApplicationLoader.applicationContext = savedAppContext;
        ApplicationLoader.applicationHandler = savedAppHandler;
    }

    /**
     * Independent regression #1 (V3 reproduced {@code durable=true restored=true}).
     * A superseded cleanup must NEVER falsely report durable logout while a newer cleanup is pending
     * and the outgoing encrypted token remains readable on disk.
     */
    @Test
    public void duplicateLogout() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok1", UID_A, exp)));

        long v1 = store.beginLogoutCleanup(SCOPE_A);
        long v2 = store.beginLogoutCleanup(SCOPE_A);
        assertTrue(v2 > v1);

        EveSecureSessionStore.CleanupStatus statusV1 = store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1);
        boolean durableV1 = store.clearScopeIfVersionMatches(prefs, SCOPE_A, v1);
        assertEquals(EveSecureSessionStore.CleanupStatus.PENDING_CLEANUP, statusV1);
        assertFalse("Superseded logout v1 must never certify durability while v2 is pending", durableV1);

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNotNull("Outgoing record is still on disk until v2 runs",
                fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    /**
     * Independent regression #2 (V3 reproduced {@code edits=2 saved=true marker=true restored=false}).
     * Fresh durable login must atomically write encrypted {@code v3} and retire {@code pending_logout_v1_}
     * in a single {@code commit()}, eliminating the split-commit failure window.
     */
    @Test
    public void markerFailure() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 10_000L).commit();

        AtomicInteger commitCount = new AtomicInteger(0);
        AtomicBoolean failAll = new AtomicBoolean(false);
        AtomicBoolean failMarker = new AtomicBoolean(true);
        SharedPreferences wrapped = wrapPrefs(prefs, commitCount, failAll, failMarker, null);

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome outcome = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_fresh", UID_A, exp), -1L, null);

        // Single atomic commit: either both v3 write and marker removal fail together, or both succeed together.
        assertEquals("Fresh login + marker retirement must use exactly one commit()", 1, commitCount.get());
        assertEquals(EveSecureSessionStore.PersistResult.FAILED_STORAGE, outcome.result);
        assertTrue("Marker must stay present when atomic commit fails",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertFalse("Encrypted v3 record must not be written when atomic commit fails",
                prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));

        // Retry with healthy storage succeeds in ONE commit and survives fresh-store reconstruction.
        commitCount.set(0);
        failMarker.set(false);
        EveSecureSessionStore.WriteOutcome retry = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_fresh", UID_A, exp), -1L, null);
        assertEquals(1, commitCount.get());
        assertEquals(EveSecureSessionStore.PersistResult.PERSISTED, retry.result);
        assertFalse("pending_logout_v1_ must be retired atomically with fresh login",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord restored = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull(restored);
        assertEquals("tok_fresh", restored.token);
    }

    /**
     * Independent control #3: single completed logout durably removes outgoing session.
     */
    @Test
    public void completedLogout() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_out", UID_A, exp)));

        long v1 = store.beginLogoutCleanup(SCOPE_A);
        assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertFalse(EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull(fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    /**
     * Independent control #4: durable logout followed by fresh durable login survives store restart.
     */
    @Test
    public void successfulRelogin() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_old", UID_A, exp)));

        long v1 = store.beginLogoutCleanup(SCOPE_A);
        assertTrue(store.clearScopeIfVersionMatches(prefs, SCOPE_A, v1));
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_new", UID_A, exp)));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord restored = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull(restored);
        assertEquals("tok_new", restored.token);
    }

    @Test
    public void duplicateLogout_followedByFailedCleanup_keepsFencedAndReturnsFalse() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        AtomicBoolean failRemove = new AtomicBoolean(true);
        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider,
                (p, k, v) -> p.edit().putString(k, v).commit(),
                javax.crypto.Cipher::getInstance,
                (p, s, extra) -> {
                    if (failRemove.get()) {
                        return false;
                    }
                    SharedPreferences.Editor ed = p.edit();
                    EveSecureSessionStore.clearScope(ed, s);
                    return ed.commit();
                });

        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok1", UID_A, exp)));
        long v1 = store.beginLogoutCleanup(SCOPE_A);
        long v2 = store.beginLogoutCleanup(SCOPE_A);

        assertEquals(EveSecureSessionStore.CleanupStatus.PENDING_CLEANUP,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1));
        assertEquals(EveSecureSessionStore.CleanupStatus.FAILED,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v2));
        assertTrue("Failed cleanup must write pending_logout_v1_ marker",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull("Fresh store must fail closed when pending_logout_v1_ marker is present",
                fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));

        // Retrying v2 after storage recovers succeeds and durably clears disk.
        failRemove.set(false);
        assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v2));
        assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertFalse(EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
    }

    @Test
    public void duplicateLogout_secondFinishesFirst_thenDelayedFirstReportsDurable() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok1", UID_A, exp)));

        long v1 = store.beginLogoutCleanup(SCOPE_A);
        long v2 = store.beginLogoutCleanup(SCOPE_A);

        assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v2));
        assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull(fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    @Test
    public void overlappingLogout_followedByImmediateRelogin_reportsSupersededAndKeepsNewSession() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_old", UID_A, exp)));

        long v1 = store.beginLogoutCleanup(SCOPE_A);
        long v2 = store.beginLogoutCleanup(SCOPE_A);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_relogin", UID_A, exp)));

        assertEquals(EveSecureSessionStore.CleanupStatus.SUPERSEDED_BY_LOGIN,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1));
        assertEquals(EveSecureSessionStore.CleanupStatus.SUPERSEDED_BY_LOGIN,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v2));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord restored = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull(restored);
        assertEquals("tok_relogin", restored.token);
    }

    @Test
    public void overlappingLogout_withNullCallbacks_viaAuthManager_fencesUntilFinalCleanup() throws Exception {
        setTelegramAccount(0, 51001L, "Alice");
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        CountDownLatch firstRemoveEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstRemove = new CountDownLatch(1);
        AtomicInteger removeCalls = new AtomicInteger(0);
        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider,
                (p, k, v) -> p.edit().putString(k, v).commit(),
                javax.crypto.Cipher::getInstance,
                (p, s, extra) -> {
                    int call = removeCalls.incrementAndGet();
                    if (call == 1) {
                        firstRemoveEntered.countDown();
                        try {
                            assertTrue("Timed out waiting to release first remove",
                                    releaseFirstRemove.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                    SharedPreferences.Editor ed = p.edit();
                    EveSecureSessionStore.clearScope(ed, s);
                    if (extra != null) {
                        for (String key : extra) {
                            if (key != null && !key.isEmpty()) {
                                ed.remove(key);
                            }
                        }
                    }
                    return ed.commit();
                });

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_null_cb", UID_A, exp)));

        // Production callers (LaunchActivity, LogoutActivity, EveTelegramSessionManager) pass null callbacks.
        auth.signOutForTelegramLogout(0, null);
        assertTrue(firstRemoveEntered.await(5, TimeUnit.SECONDS));
        try {
            auth.signOutForTelegramLogout(0, null);
        } finally {
            releaseFirstRemove.countDown();
        }
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull("Overlapping null-callback logouts must leave zero readable session",
                fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
    }

    @Test
    public void reloginWithUnavailableKeystore_failsWithoutWritingPlaintextOrRemovingMarker() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 5_000L).commit();

        keyProvider.unavailable = true;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome outcome = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_no_ks", UID_A, exp), -1L, null);

        assertEquals(EveSecureSessionStore.PersistResult.FAILED_KEYSTORE, outcome.result);
        assertTrue(EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertFalse(prefs.contains(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A));
    }

    @Test
    public void legacyCustomPersistHook_markerRetirementFailure_rollsBackEncryptedWrite() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 5_000L).commit();

        AtomicInteger commitCount = new AtomicInteger(0);
        AtomicBoolean failAll = new AtomicBoolean(false);
        AtomicBoolean failMarker = new AtomicBoolean(true);
        SharedPreferences wrapped = wrapPrefs(prefs, commitCount, failAll, failMarker, null);

        // Legacy custom PersistHook overrides ONLY commitEncrypted (not commitEncryptedAndRemove).
        EveSecureSessionStore.PersistHook legacyHook = (p, k, v) -> p.edit().putString(k, v).commit();
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider, legacyHook);

        EveSecureSessionStore.WriteOutcome outcome = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_legacy_hook", UID_A, exp), -1L, null);

        assertEquals("Legacy split-write marker failure must fail storage",
                EveSecureSessionStore.PersistResult.FAILED_STORAGE, outcome.result);
        assertTrue("pending_logout_v1_ must remain intact",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertFalse("Rollback must remove unconfirmed encrypted v3 write",
                prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull(fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    @Test
    public void atomicPersistenceFailure_preservesPriorValidSession() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_v1", UID_A, exp)));

        AtomicInteger commitCount = new AtomicInteger(0);
        AtomicBoolean failAll = new AtomicBoolean(true);
        AtomicBoolean failMarker = new AtomicBoolean(false);
        SharedPreferences wrapped = wrapPrefs(prefs, commitCount, failAll, failMarker, null);

        EveSecureSessionStore.WriteOutcome outcome = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_v2_fail", UID_A, exp), -1L, null);
        assertEquals(EveSecureSessionStore.PersistResult.FAILED_STORAGE, outcome.result);
        assertEquals(1, commitCount.get());

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord restored = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull(restored);
        assertEquals("tok_v1", restored.token);
    }

    @Test
    public void concurrentRefreshAndLegacyMigration_withPendingLogoutMarker_failsClosed() throws Exception {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        prefs.edit()
                .putString(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A, "tok_legacy_v2")
                .putString(EveSecureSessionStore.LEGACY_V2_UID_PREFIX + SCOPE_A, UID_A)
                .putLong(EveSecureSessionStore.LEGACY_V2_EXP_PREFIX + SCOPE_A, exp)
                .commit();

        CountDownLatch hookEntered = new CountDownLatch(1);
        CountDownLatch releaseHook = new CountDownLatch(1);
        AtomicBoolean markerInjected = new AtomicBoolean(false);
        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider,
                new EveSecureSessionStore.PersistHook() {
                    @Override
                    public boolean commitEncrypted(@NonNull SharedPreferences p, @NonNull String k, @NonNull String v) {
                        return p.edit().putString(k, v).commit();
                    }

                    @Override
                    public boolean commitEncryptedAndRemove(
                            @NonNull SharedPreferences p,
                            @NonNull String k,
                            @NonNull String v,
                            @Nullable String[] keysToRemove) {
                        if (markerInjected.compareAndSet(false, true)) {
                            hookEntered.countDown();
                            try {
                                assertTrue(releaseHook.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return false;
                            }
                        }
                        SharedPreferences.Editor ed = p.edit().putString(k, v);
                        if (keysToRemove != null) {
                            for (String rk : keysToRemove) {
                                if (rk != null && !rk.isEmpty()) {
                                    ed.remove(rk);
                                }
                            }
                        }
                        return ed.commit();
                    }
                });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<EveSecureSessionStore.ReadOutcome> migration = pool.submit(
                    () -> store.readAndMigrateOutcome(prefs, SCOPE_A, UID_A, now, 0L, null));
            assertTrue(hookEntered.await(5, TimeUnit.SECONDS));
            try {
                // Concurrent logout writes pending marker while migration commit is in flight.
                store.beginLogoutCleanup(SCOPE_A);
                prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now).commit();
            } finally {
                releaseHook.countDown();
            }
            EveSecureSessionStore.ReadOutcome outcome = migration.get(5, TimeUnit.SECONDS);
            assertEquals(EveSecureSessionStore.ReadStatus.INVALID, outcome.status);
            assertNull(outcome.record);
            assertTrue("Pending logout marker must survive concurrent migration rollback",
                    EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));

            EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
            assertNull(fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
        } finally {
            releaseHook.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void accountALogout_keepsAccountBValid_andPreservesPendingExamAndDeleteMetadata() {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);

        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tokA", UID_A, exp)));
        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_B, new EveSecureSessionStore.SessionRecord("tokB", UID_B, exp)));

        String pendingExamKey = "pending_exam_submit_v1_attempt_99";
        String pendingDeleteKey = "pending_delete_cleanup_v1_tok_del_1";
        prefs.edit()
                .putString(pendingExamKey, "{\"attemptId\":\"attempt_99\"}")
                .putString(pendingDeleteKey, "{\"uid\":\"tg:51001\",\"state\":\"PREPARED\"}")
                .commit();

        long vA = store.beginLogoutCleanup(SCOPE_A);
        assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, vA, "account_profile_json_" + SCOPE_A));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull(fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
        EveSecureSessionStore.SessionRecord recB = fresh.readAndMigrate(prefs, SCOPE_B, UID_B, now, 0L);
        assertNotNull(recB);
        assertEquals("tokB", recB.token);
        assertTrue("Pending exam submission metadata must be preserved across logout",
                prefs.contains(pendingExamKey));
        assertTrue("Pending account-deletion cleanup metadata must be preserved across logout",
                prefs.contains(pendingDeleteKey));
    }

    @Test
    public void lockFreeOverlappingBeginLogoutDuringRemoveHook_reportsPendingCleanup() throws Exception {
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        CountDownLatch removeEntered = new CountDownLatch(1);
        CountDownLatch releaseRemove = new CountDownLatch(1);
        AtomicReference<Long> v2Ref = new AtomicReference<>(-1L);

        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider,
                (p, k, v) -> p.edit().putString(k, v).commit(),
                javax.crypto.Cipher::getInstance,
                (p, s, extra) -> {
                    removeEntered.countDown();
                    try {
                        assertTrue(releaseRemove.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    SharedPreferences.Editor ed = p.edit();
                    EveSecureSessionStore.clearScope(ed, s);
                    return ed.commit();
                });

        assertTrue(store.writeAndCleanLegacy(prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("tok_race", UID_A, exp)));
        long v1 = store.beginLogoutCleanup(SCOPE_A);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<EveSecureSessionStore.CleanupStatus> firstCleanup = pool.submit(
                    () -> store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v1));
            assertTrue(removeEntered.await(5, TimeUnit.SECONDS));
            try {
                // Second lock-free logout begins while v1 is executing removeScope.
                v2Ref.set(store.beginLogoutCleanup(SCOPE_A));
            } finally {
                releaseRemove.countDown();
            }
            assertEquals(EveSecureSessionStore.CleanupStatus.PENDING_CLEANUP,
                    firstCleanup.get(5, TimeUnit.SECONDS));
            assertEquals(EveSecureSessionStore.CleanupStatus.COMPLETED_DURABLE,
                    store.clearScopeIfVersionMatchesStatus(prefs, SCOPE_A, v2Ref.get()));
        } finally {
            releaseRemove.countDown();
            pool.shutdownNow();
        }
    }
}
