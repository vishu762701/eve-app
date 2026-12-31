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
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Deterministic regressions for V4/V5 legacy v2 preservation during rejected non-invalidating
 * encrypted writes, contrasted with explicit logout/invalidation cleanup.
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
public class V4LegacyGuardTest {

    private static final String PREFS_NAME = "eve_auth_session";
    private static final String SCOPE_A = "tg_15005";
    private static final String UID_A = "tg:15005";
    private static final String SCOPE_B = "tg_15006";
    private static final String UID_B = "tg:15006";

    private ApplicationLoader savedLoaderInstance;
    private Context savedAppContext;
    private android.os.Handler savedAppHandler;
    private int savedSelectedAccount;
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

    private static SharedPreferences wrapPrefs(
            @NonNull SharedPreferences delegate,
            @NonNull AtomicInteger commitCount,
            @NonNull AtomicBoolean failAllCommits,
            @NonNull AtomicBoolean failNextMarkerRemovalCommit) {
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
                                        }
                                    }
                                    if ("commit".equals(name)) {
                                        commitCount.incrementAndGet();
                                        if (failAllCommits.get()) {
                                            return Boolean.FALSE;
                                        }
                                        if (removesPendingMarker.get()
                                                && failNextMarkerRemovalCommit.compareAndSet(true, false)) {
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

    private static void seedLegacyV2(
            @NonNull SharedPreferences target,
            @NonNull String scope,
            @NonNull String uid,
            @NonNull String token,
            long expiresAtMs) {
        target.edit()
                .putString(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + scope, token)
                .putString(EveSecureSessionStore.LEGACY_V2_UID_PREFIX + scope, uid)
                .putLong(EveSecureSessionStore.LEGACY_V2_EXP_PREFIX + scope, expiresAtMs)
                .commit();
    }

    private static void setTelegramAccount(int slot, long userId, @NonNull String firstName) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = userId;
        user.first_name = firstName;
        UserConfig.getInstance(slot).setCurrentUser(user);
        UserConfig.selectedAccount = slot;
    }

    private static EveSecureSessionStore.WriteGuard rejectOnceEncKeyVisible(
            @NonNull SharedPreferences target,
            @NonNull String scope) {
        AtomicBoolean rejected = new AtomicBoolean(false);
        return () -> {
            if (rejected.get()) {
                return false;
            }
            if (target.contains(EveSecureSessionStore.encKey(scope))) {
                rejected.set(true);
                return false;
            }
            return true;
        };
    }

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
     * Independent control #1: a fresh store reads and migrates a valid legacy v2 record.
     */
    @Test
    public void legacyControl() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original", exp);

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord rec = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull(rec);
        assertEquals("original", rec.token);
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertFalse(prefs.contains(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A));
    }

    /**
     * Independent regression #2 (V4 reproduced loss of previous owner's valid legacy v2 session).
     * When a fresh encrypted replacement write is rejected by WriteGuard immediately after encKey
     * becomes visible (non-invalidating switch), rollback removes only the rejected v3 record and
     * preserves the original valid legacy v2 session untouched (zero plaintext rewrites).
     */
    @Test
    public void ownerSwitchDuringFirstEncryptedSave() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original", exp);

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteGuard guard = rejectOnceEncKeyVisible(prefs, SCOPE_A);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("replacement", UID_A, exp), -1L, guard);

        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, out.result);
        assertFalse("Rejected replacement v3 record must be removed",
                prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord restored = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull("The previous owner lost the valid session", restored);
        assertEquals("original", restored.token);
    }

    @Test
    public void existingEncryptedV3_rejectedNonInvalidatingReplacement_restoresPreviousV3() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("prev_v3", UID_A, exp)));
        String prevCiphertext = prefs.getString(EveSecureSessionStore.encKey(SCOPE_A), null);
        assertNotNull(prevCiphertext);

        AtomicBoolean rejected = new AtomicBoolean(false);
        EveSecureSessionStore.WriteGuard guard = () -> {
            if (rejected.get()) {
                return false;
            }
            String cur = prefs.getString(EveSecureSessionStore.encKey(SCOPE_A), null);
            if (cur != null && !cur.equals(prevCiphertext)) {
                rejected.set(true);
                return false;
            }
            return true;
        };

        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("rejected_v3", UID_A, exp), -1L, guard);
        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, out.result);
        assertEquals(prevCiphertext, prefs.getString(EveSecureSessionStore.encKey(SCOPE_A), null));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord restored = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        assertNotNull(restored);
        assertEquals("prev_v3", restored.token);
    }

    @Test
    public void genuineLogoutDuringReplacement_clearsBothNewV3AndLegacyV2() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);

        AtomicBoolean loggedOut = new AtomicBoolean(false);
        EveSecureSessionStore[] holder = new EveSecureSessionStore[1];
        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider,
                (p, k, v) -> {
                    boolean ok = p.edit().putString(k, v).commit();
                    if (loggedOut.compareAndSet(false, true)) {
                        holder[0].beginLogoutCleanup(SCOPE_A);
                    }
                    return ok;
                });
        holder[0] = store;

        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("replacement", UID_A, exp), -1L, null);
        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, out.result);
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertFalse("Real logout must never revive outgoing legacy v2 session",
                prefs.contains(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertNull(fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    @Test
    public void accountSwitchWithoutLogout_preservesAccountASessionWhileAccountBBecomesActive() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        setTelegramAccount(0, 15005L, "Alice");
        seedLegacyV2(prefs, SCOPE_A, UID_A, "alice_orig_v2", exp);

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome outA = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("alice_stale", UID_A, exp),
                -1L, rejectOnceEncKeyVisible(prefs, SCOPE_A));
        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, outA.result);

        setTelegramAccount(1, 15006L, "Bob");
        assertTrue(store.writeAndCleanLegacy(
                prefs, SCOPE_B, new EveSecureSessionStore.SessionRecord("bob_v3", UID_B, exp)));

        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord recA = fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L);
        EveSecureSessionStore.SessionRecord recB = fresh.readAndMigrate(prefs, SCOPE_B, UID_B, now, 0L);
        assertNotNull(recA);
        assertEquals("alice_orig_v2", recA.token);
        assertNotNull(recB);
        assertEquals("bob_v3", recB.token);
    }

    @Test
    public void keystoreUnavailableDuringReplacement_preservesLegacyV2AndWritesNoPlaintext() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);

        keyProvider.unavailable = true;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("new_no_ks", UID_A, exp), -1L, null);

        assertEquals(EveSecureSessionStore.PersistResult.FAILED_KEYSTORE, out.result);
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertEquals("original_v2",
                prefs.getString(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A, null));
    }

    @Test
    public void failedAtomicPersistence_preservesLegacyV2AndPendingMarker() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 5_000L).commit();

        AtomicInteger commits = new AtomicInteger(0);
        AtomicBoolean failAll = new AtomicBoolean(true);
        AtomicBoolean failMarker = new AtomicBoolean(false);
        SharedPreferences wrapped = wrapPrefs(prefs, commits, failAll, failMarker);

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("new_fail", UID_A, exp), -1L, null);

        assertEquals(EveSecureSessionStore.PersistResult.FAILED_STORAGE, out.result);
        assertEquals(1, commits.get());
        assertTrue(EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertEquals("original_v2",
                prefs.getString(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A, null));
        assertNull("Pending logout marker must still fail closed on cold read",
                new EveSecureSessionStore(keyProvider).readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    @Test
    public void successfulFreshReplacement_retiresPendingMarkerAndRemovesLegacyV2() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 5_000L).commit();

        AtomicInteger commits = new AtomicInteger(0);
        AtomicBoolean failAll = new AtomicBoolean(false);
        AtomicBoolean failMarker = new AtomicBoolean(false);
        SharedPreferences wrapped = wrapPrefs(prefs, commits, failAll, failMarker);

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("fresh_v3", UID_A, exp), -1L, null);

        assertEquals(EveSecureSessionStore.PersistResult.PERSISTED, out.result);
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertFalse(EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertFalse(prefs.contains(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A));
        assertEquals("fresh_v3",
                new EveSecureSessionStore(keyProvider).readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L).token);
    }

    @Test
    public void pendingLogoutMarkerWithStaleReplacement_restoresMarkerAndFailsClosed() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 5_000L).commit();

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("stale_v3", UID_A, exp),
                -1L, rejectOnceEncKeyVisible(prefs, SCOPE_A));

        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, out.result);
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertTrue("Non-invalidating rollback must restore retired pending_logout_v1_ marker",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertNull("Pending logout marker must block reviving legacy v2 session",
                new EveSecureSessionStore(keyProvider).readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L));
    }

    @Test
    public void newerDurableLoginSupersedesOlderOperation_keepsNewerSession() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        long oldVersion = store.currentScopeVersion(SCOPE_A);
        EveSecureSessionStore.WriteOutcome newer = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("newer_v3", UID_A, exp), -1L, null);
        assertEquals(EveSecureSessionStore.PersistResult.PERSISTED, newer.result);

        EveSecureSessionStore.WriteOutcome stale = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("older_v3", UID_A, exp), oldVersion, null);
        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, stale.result);
        assertEquals("newer_v3",
                new EveSecureSessionStore(keyProvider).readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L).token);
    }

    @Test
    public void legacyCustomPersistHookFailure_preservesLegacyV2AndMetadataWithoutPlaintextRewrite() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);
        prefs.edit()
                .putLong(EveSecureSessionStore.pendingLogoutKey(SCOPE_A), now - 5_000L)
                .putString("pending_exam_submit_v1_attempt_55", "{\"id\":\"55\"}")
                .putString("pending_delete_cleanup_v1_del_55", "{\"state\":\"PREPARED\"}")
                .commit();

        AtomicInteger commits = new AtomicInteger(0);
        AtomicBoolean failAll = new AtomicBoolean(false);
        AtomicBoolean failMarker = new AtomicBoolean(true);
        SharedPreferences wrapped = wrapPrefs(prefs, commits, failAll, failMarker);

        EveSecureSessionStore.PersistHook legacyHook = (p, k, v) -> p.edit().putString(k, v).commit();
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider, legacyHook);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                wrapped, SCOPE_A, new EveSecureSessionStore.SessionRecord("replacement", UID_A, exp), -1L, null);

        assertEquals(EveSecureSessionStore.PersistResult.FAILED_STORAGE, out.result);
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(SCOPE_A)));
        assertTrue(EveSecureSessionStore.hasPendingLogoutMarker(prefs, SCOPE_A));
        assertEquals("original_v2",
                prefs.getString(EveSecureSessionStore.LEGACY_V2_JWT_PREFIX + SCOPE_A, null));
        assertTrue(prefs.contains("pending_exam_submit_v1_attempt_55"));
        assertTrue(prefs.contains("pending_delete_cleanup_v1_del_55"));
    }

    @Test
    public void staleRollback_preservesPendingExamAndDeletionMetadata() {
        long now = System.currentTimeMillis();
        long exp = now + 3_600_000L;
        seedLegacyV2(prefs, SCOPE_A, UID_A, "original_v2", exp);
        prefs.edit()
                .putString("pending_exam_submit_v1_attempt_77", "{\"id\":\"77\"}")
                .putString("pending_delete_cleanup_v1_del_77", "{\"state\":\"PREPARED\"}")
                .commit();

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.WriteOutcome out = store.writeAndCleanLegacyOutcome(
                prefs, SCOPE_A, new EveSecureSessionStore.SessionRecord("rejected", UID_A, exp),
                -1L, rejectOnceEncKeyVisible(prefs, SCOPE_A));

        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, out.result);
        assertTrue(prefs.contains("pending_exam_submit_v1_attempt_77"));
        assertTrue(prefs.contains("pending_delete_cleanup_v1_del_77"));
        EveSecureSessionStore fresh = new EveSecureSessionStore(keyProvider);
        assertEquals("original_v2", fresh.readAndMigrate(prefs, SCOPE_A, UID_A, now, 0L).token);
    }
}
