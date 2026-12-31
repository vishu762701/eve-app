package org.telegram.ui.eve.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.util.Base64;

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

import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.ProviderException;
import java.security.UnrecoverableKeyException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.SecretKey;

/**
 * JVM / Robolectric tests for {@link EveSecureSessionStore} and {@link EveAuthManager} integration.
 *
 * Uses a synthetic in-memory AES-256 {@link EveSecureSessionStore.KeyProvider} because
 * hardware-backed {@code AndroidKeyStore} is unavailable on the JVM. These tests verify
 * encryption format, AAD binding, atomic lifecycle ordering, Keystore error classification,
 * strict expiry validation, main-thread storage avoidance, and plaintext-fallback prevention —
 * NOT hardware-backed Keystore behavior on physical Android devices.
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
public class EveSecureSessionStoreTest {

    /**
     * Test-only shadow preventing {@link UserConfig#setCurrentUser}'s asynchronous promo/reaction
     * warm-up from dereferencing a null {@code MessagesStorage.getDatabase()} under Robolectric.
     */
    @org.robolectric.annotation.Implements(org.telegram.messenger.MediaDataController.class)
    public static class ShadowMediaDataControllerNoPromo {
        @org.robolectric.annotation.Implementation
        public void loadPremiumPromo(boolean cache) {
        }

        @org.robolectric.annotation.Implementation
        public void loadReactions(boolean cache, Integer lastHash) {
        }
    }

    private static final String PREFS_NAME = "eve_auth_session";

    private SharedPreferences prefs;
    private InMemoryKeyProvider keyProvider;

    private static final class InMemoryKeyProvider implements EveSecureSessionStore.KeyProvider {
        @Nullable
        SecretKey key;
        boolean unavailable;
        boolean missingKey;
        boolean invalidatedKey;
        final AtomicInteger getCalls = new AtomicInteger(0);
        final AtomicInteger lookupCalls = new AtomicInteger(0);
        final AtomicInteger refreshHandleCalls = new AtomicInteger(0);
        final AtomicInteger invalidateCalls = new AtomicInteger(0);
        final AtomicInteger mainThreadCalls = new AtomicInteger(0);

        InMemoryKeyProvider() throws Exception {
            this.key = generateAes256Key();
        }

        static SecretKey generateAes256Key() throws Exception {
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256);
            return gen.generateKey();
        }

        private void recordThread() {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                mainThreadCalls.incrementAndGet();
            }
        }

        @Override
        @Nullable
        public SecretKey getOrCreateKey() {
            recordThread();
            getCalls.incrementAndGet();
            if (unavailable) {
                return null;
            }
            if (key == null || missingKey || invalidatedKey) {
                try {
                    key = generateAes256Key();
                    missingKey = false;
                    invalidatedKey = false;
                } catch (Exception e) {
                    return null;
                }
            }
            return key;
        }

        @Override
        @NonNull
        public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
            recordThread();
            lookupCalls.incrementAndGet();
            if (unavailable) {
                return EveSecureSessionStore.KeyLookupResult.unavailable();
            }
            if (invalidatedKey) {
                return EveSecureSessionStore.KeyLookupResult.invalidated();
            }
            if (missingKey || key == null) {
                return EveSecureSessionStore.KeyLookupResult.missing();
            }
            return EveSecureSessionStore.KeyLookupResult.found(key);
        }

        @Override
        public void refreshKeyHandle() {
            recordThread();
            refreshHandleCalls.incrementAndGet();
        }

        @Override
        public void invalidateKey() {
            recordThread();
            invalidateCalls.incrementAndGet();
            key = null;
            invalidatedKey = false;
            missingKey = true;
        }
    }

    private static void setRealTelegramAccount(int account, long userId, @NonNull String firstName) {
        TLRPC.TL_user tgUser = new TLRPC.TL_user();
        tgUser.id = userId;
        tgUser.first_name = firstName;
        UserConfig.getInstance(account).setCurrentUser(tgUser);
        UserConfig.selectedAccount = account;
    }

    private static void awaitLatch(@NonNull CountDownLatch latch, @NonNull String label) throws InterruptedException {
        assertTrue("Timed out waiting for " + label, latch.await(5, TimeUnit.SECONDS));
    }

    @Before
    public void setUp() throws Exception {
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
        keyProvider = new InMemoryKeyProvider();
    }

    @After
    public void tearDown() throws Exception {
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
        UserConfig.selectedAccount = 0;
        prefs.edit().clear().commit();
    }

    @Test
    public void encryptPersistAndColdReopen_hidesPlaintextAndKeysAndUsesRandomIv() {
        String scope = "tg_12345";
        String uid = "tg:12345";
        String token = "eyJhbGciOiJIUzI1NiJ9.synthetic-student-payload.sig1";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord(token, uid, exp)));

        String storedFirst = prefs.getString(EveSecureSessionStore.encKey(scope), null);
        assertNotNull(storedFirst);
        assertTrue(storedFirst.startsWith("v3:"));
        assertFalse("Plaintext token must never be stored", storedFirst.contains(token));
        assertFalse("Plaintext uid must never be stored", storedFirst.contains(uid));
        assertFalse("Legacy v2 token must not be written", prefs.contains("student_jwt_v2_" + scope));

        // Verify raw key bytes never appear in SharedPreferences.
        byte[] rawKey = keyProvider.key != null ? keyProvider.key.getEncoded() : null;
        String keyB64 = rawKey != null ? Base64.encodeToString(rawKey, Base64.NO_WRAP) : "";
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String value = String.valueOf(entry.getValue());
            assertFalse("Key material must never be stored in SharedPreferences",
                    !keyB64.isEmpty() && value.contains(keyB64));
        }

        // Second write uses a fresh random IV so ciphertext differs.
        assertTrue(writer.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord(token, uid, exp)));
        String storedSecond = prefs.getString(EveSecureSessionStore.encKey(scope), null);
        assertNotEquals("Each write must use a fresh randomized IV", storedFirst, storedSecond);

        // Cold reopen with a brand-new store instance recovers the exact record.
        EveSecureSessionStore reopened = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord loaded = reopened.readAndMigrate(
                prefs, scope, uid, System.currentTimeMillis(), 60_000L);
        assertNotNull(loaded);
        assertEquals(token, loaded.token);
        assertEquals(uid, loaded.uid);
        assertEquals(exp, loaded.expiresAtMs);
    }

    @Test
    public void aadBindingAndTampering_failClosedWithoutErasingOtherAccountsOrProfiles() {
        String scopeA = "tg_1001";
        String uidA = "tg:1001";
        String scopeB = "tg_2002";
        String uidB = "tg:2002";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeA, new EveSecureSessionStore.SessionRecord("tok_a", uidA, exp)));
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeB, new EveSecureSessionStore.SessionRecord("tok_b", uidB, exp)));
        prefs.edit()
                .putString("account_profile_json_" + scopeA, "{\"uid\":\"tg:1001\"}")
                .putString("pending_delete_cleanup_v1_marker", "preserve-me")
                .commit();

        // Copy A's encrypted blob into B's slot -> AAD mismatch must fail closed.
        String blobA = prefs.getString(EveSecureSessionStore.encKey(scopeA), null);
        prefs.edit().putString(EveSecureSessionStore.encKey(scopeB), blobA).commit();
        assertNull(store.readAndMigrate(prefs, scopeB, uidB, System.currentTimeMillis(), 0L));
        assertFalse("Corrupt copied v3 entry must be removed", prefs.contains(EveSecureSessionStore.encKey(scopeB)));
        assertEquals("Tag mismatch must not wipe device-wide key", 0, keyProvider.invalidateCalls.get());

        // Account A remains valid and unrelated metadata stays intact.
        EveSecureSessionStore.SessionRecord loadedA = store.readAndMigrate(
                prefs, scopeA, uidA, System.currentTimeMillis(), 0L);
        assertNotNull(loadedA);
        assertEquals("tok_a", loadedA.token);
        assertNotNull(prefs.getString("account_profile_json_" + scopeA, null));
        assertEquals("preserve-me", prefs.getString("pending_delete_cleanup_v1_marker", null));

        // Flip one byte in A's ciphertext -> fails closed without affecting key.
        byte[] raw = Base64.decode(blobA.substring(3), Base64.NO_WRAP);
        raw[raw.length - 1] ^= 0x55;
        String tampered = "v3:" + Base64.encodeToString(raw, Base64.NO_WRAP);
        prefs.edit().putString(EveSecureSessionStore.encKey(scopeA), tampered).commit();
        assertNull(store.readAndMigrate(prefs, scopeA, uidA, System.currentTimeMillis(), 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scopeA)));
        assertNotNull(prefs.getString("account_profile_json_" + scopeA, null));
        assertEquals("preserve-me", prefs.getString("pending_delete_cleanup_v1_marker", null));
    }

    @Test
    public void missingOrRotatedKey_clearsOnlyUnreadableV3AndPreservesProfileAndPending() throws Exception {
        String scope = "tg_3003";
        String uid = "tg:3003";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("tok_3", uid, exp)));
        prefs.edit()
                .putString("account_profile_json_" + scope, "{\"uid\":\"tg:3003\"}")
                .putString("pending_delete_cleanup_v1_other", "keep")
                .commit();

        // Simulate OS wiping / replacing the Keystore key.
        keyProvider.key = InMemoryKeyProvider.generateAes256Key();

        assertNull(store.readAndMigrate(prefs, scope, uid, System.currentTimeMillis(), 0L));
        assertFalse("Unreadable v3 record must be removed so reauth runs cleanly",
                prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertNotNull(prefs.getString("account_profile_json_" + scope, null));
        assertEquals("keep", prefs.getString("pending_delete_cleanup_v1_other", null));
    }

    @Test
    public void legacyV2Migration_upgradesToV3RemovesV2AndHandlesInterruptedMigration() {
        String scope = "tg_4004";
        String uid = "tg:4004";
        long exp = System.currentTimeMillis() + 600_000L;

        // 1. Valid legacy v2 record migrates to encrypted v3 and removes v2 keys.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "legacy.v2.token")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .putString("account_profile_json_" + scope, "{\"uid\":\"tg:4004\"}")
                .commit();

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveSecureSessionStore.SessionRecord migrated = store.readAndMigrate(
                prefs, scope, uid, System.currentTimeMillis(), 0L);
        assertNotNull(migrated);
        assertEquals("legacy.v2.token", migrated.token);
        assertTrue("Encrypted v3 record must exist after migration",
                prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Legacy v2 token must be removed after v3 commit",
                prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains("student_jwt_exp_v2_" + scope));
        assertFalse(prefs.contains("student_jwt_uid_v2_" + scope));
        assertNotNull(prefs.getString("account_profile_json_" + scope, null));

        // 2. Interrupted migration: v3 committed before v2 deletion -> prefers v3 and cleans leftover v2.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "stale.v2.leftover")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        EveSecureSessionStore.SessionRecord recovered = store.readAndMigrate(
                prefs, scope, uid, System.currentTimeMillis(), 0L);
        assertNotNull(recovered);
        assertEquals("legacy.v2.token", recovered.token);
        assertFalse("Leftover v2 must be removed", prefs.contains("student_jwt_v2_" + scope));

        // 3. Interrupted migration where v3 commit fails -> preserves valid v2 record without data loss.
        String scopeFail = "tg_4005";
        String uidFail = "tg:4005";
        prefs.edit()
                .putString("student_jwt_v2_" + scopeFail, "surviving.v2.token")
                .putLong("student_jwt_exp_v2_" + scopeFail, exp)
                .putString("student_jwt_uid_v2_" + scopeFail, uidFail)
                .commit();
        EveSecureSessionStore failingCommitStore = new EveSecureSessionStore(
                keyProvider, (p, k, v) -> false);
        EveSecureSessionStore.SessionRecord kept = failingCommitStore.readAndMigrate(
                prefs, scopeFail, uidFail, System.currentTimeMillis(), 0L);
        assertNotNull(kept);
        assertEquals("surviving.v2.token", kept.token);
        assertTrue("Valid v2 must remain when v3 commit fails",
                prefs.contains("student_jwt_v2_" + scopeFail));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scopeFail)));

        // 4. Corrupt v3 with stale v2 present must NOT downgrade to plaintext v2.
        prefs.edit()
                .putString(EveSecureSessionStore.encKey(scope), "v3:not-valid-base64!!!")
                .putString("student_jwt_v2_" + scope, "downgrade.v2.token")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        assertNull(store.readAndMigrate(prefs, scope, uid, System.currentTimeMillis(), 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
    }

    @Test
    public void expiredMismatchedAndLegacyV1Records_failClosedWithoutMigrating() {
        String scope = "tg_5005";
        String uid = "tg:5005";
        long now = System.currentTimeMillis();
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);

        // Expired v2 is cleaned up and never migrated.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "expired.v2")
                .putLong("student_jwt_exp_v2_" + scope, now - 10_000L)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // Mismatched UID fails closed and never migrates.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "wrong.owner.v2")
                .putLong("student_jwt_exp_v2_" + scope, now + 600_000L)
                .putString("student_jwt_uid_v2_" + scope, "tg:9999")
                .commit();
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // Legacy v1 is always cleared without migrating.
        prefs.edit()
                .clear()
                .putString("student_jwt_v1_" + scope, "legacy.v1")
                .putLong("student_jwt_exp_v1_" + scope, now + 600_000L)
                .putString("student_jwt_uid_v1_" + scope, uid)
                .commit();
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains("student_jwt_v1_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
    }

    @Test
    public void keystoreUnavailable_neverWritesNewPlaintextTokensAndDefaultProviderFailsGracefully() {
        String scope = "tg_6006";
        String uid = "tg:6006";
        long exp = System.currentTimeMillis() + 600_000L;

        keyProvider.unavailable = true;
        EveSecureSessionStore unavailableStore = new EveSecureSessionStore(keyProvider);
        assertFalse(unavailableStore.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("secret.new.jwt", uid, exp)));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Must never fall back to plaintext v2 persistence",
                prefs.contains("student_jwt_v2_" + scope));

        // Default AndroidKeyStoreKeyProvider on JVM must not throw or persist plaintext.
        EveSecureSessionStore defaultStore = new EveSecureSessionStore();
        assertFalse(defaultStore.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("secret.jvm.jwt", uid, exp)));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
    }

    @Test
    public void authManagerIntegration_savesEncryptedReloadsAndClearsOnlyTargetScope() {
        setRealTelegramAccount(0, 7007L, "Kavya");

        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String otherScope = "tg_8008";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(
                prefs, otherScope, new EveSecureSessionStore.SessionRecord("other.account.jwt", "tg:8008", exp)));

        long gen = auth.getAccountGeneration(0);
        EveBackendClient.StudentSessionResponse resp =
                new EveBackendClient.StudentSessionResponse(
                        "fresh.encrypted.jwt", "tg:7007", "7007", "Kavya", exp, 600L);
        assertTrue(auth.saveStudentTokenRecordForIdentity(0, scope, "7007", gen, resp));

        // Must be stored encrypted, never plaintext.
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
        String stored = prefs.getString(EveSecureSessionStore.encKey(scope), "");
        assertFalse(stored.contains("fresh.encrypted.jwt"));

        // Evict memory cache to simulate cold reopen.
        auth.evictMemoryTokenCacheForTest(scope);
        assertEquals("fresh.encrypted.jwt",
                auth.readValidStudentTokenForIdentity(0, scope, "7007", 0L));

        // Clearing target scope removes v3/v2/v1 without touching other account.
        SharedPreferences.Editor editor = prefs.edit();
        EveSecureSessionStore.clearScope(editor, scope);
        assertTrue(editor.commit());
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(otherScope)));
        EveSecureSessionStore.SessionRecord otherLoaded = store.readAndMigrate(
                prefs, otherScope, "tg:8008", System.currentTimeMillis(), 0L);
        assertNotNull(otherLoaded);
        assertEquals("other.account.jwt", otherLoaded.token);
    }

    @Test
    public void authManagerSave_withUnavailableKeystore_neverPersistsPlaintextToken() {
        setRealTelegramAccount(0, 9009L, "Arjun");

        String scope = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;

        keyProvider.unavailable = true;
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));

        long gen = auth.getAccountGeneration(0);
        EveBackendClient.StudentSessionResponse resp =
                new EveBackendClient.StudentSessionResponse(
                        "mem.only.jwt", "tg:9009", "9009", "Arjun", exp, 600L);
        assertEquals(EveAuthManager.SessionSaveResult.MEMORY_ONLY_NOT_DURABLE,
                auth.saveStudentTokenRecordDetailed(0, scope, "9009", gen, resp));
        assertTrue(auth.saveStudentTokenRecordForIdentity(0, scope, "9009", gen, resp));

        // Memory cache works for current session, zero plaintext written to disk.
        assertEquals("mem.only.jwt",
                auth.readValidStudentTokenForIdentity(0, scope, "9009", 0L));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // After process restart (evict memory), token must NOT reappear from plaintext.
        auth.evictMemoryTokenCacheForTest(scope);
        assertNull(auth.readValidStudentTokenForIdentity(0, scope, "9009", 0L));
    }

    @Test
    public void transientKeystoreUnavailable_preservesValidV3AndMissingKeyClearsWithoutDowngrade() {
        String scope = "tg_11001";
        String uid = "tg:11001";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("survive.glitch.jwt", uid, exp)));

        // Transient unavailability must fail closed WITHOUT wiping valid encrypted ciphertext.
        keyProvider.unavailable = true;
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertTrue("Transient Keystore outage must preserve v3 ciphertext",
                prefs.contains(EveSecureSessionStore.encKey(scope)));

        // Once Keystore recovers, the original session is readable again.
        keyProvider.unavailable = false;
        EveSecureSessionStore.SessionRecord recovered = store.readAndMigrate(prefs, scope, uid, now, 0L);
        assertNotNull(recovered);
        assertEquals("survive.glitch.jwt", recovered.token);

        // Permanently missing key clears unreadable v3 AND any stale v2 (never downgrades).
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "stale.downgrade.jwt")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        keyProvider.missingKey = true;
        keyProvider.key = null;
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
    }

    @Test
    public void mismatchedCallerUid_failsClosedWithoutErasingRealOwnerV3Session() {
        String tgScope = "tg_12002";
        String tgUid = "tg:12002";
        String slotScope = "slot_0";
        String slotUid = "tg:12003";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(
                prefs, tgScope, new EveSecureSessionStore.SessionRecord("owner.tg.jwt", tgUid, exp)));
        assertTrue(store.writeAndCleanLegacy(
                prefs, slotScope, new EveSecureSessionStore.SessionRecord("owner.slot.jwt", slotUid, exp)));

        // Mismatched UID read on tg_ scope must fail closed WITHOUT deleting owner's v3 entry.
        assertNull(store.readAndMigrate(prefs, tgScope, "tg:99999", now, 0L));
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(tgScope)));
        EveSecureSessionStore.SessionRecord ownerTg = store.readAndMigrate(prefs, tgScope, tgUid, now, 0L);
        assertNotNull(ownerTg);
        assertEquals("owner.tg.jwt", ownerTg.token);

        // Mismatched UID read on slot_ scope must fail closed WITHOUT deleting slot owner's v3 entry.
        assertNull(store.readAndMigrate(prefs, slotScope, "tg:88888", now, 0L));
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(slotScope)));
        EveSecureSessionStore.SessionRecord ownerSlot = store.readAndMigrate(prefs, slotScope, slotUid, now, 0L);
        assertNotNull(ownerSlot);
        assertEquals("owner.slot.jwt", ownerSlot.token);
    }

    @Test
    public void invalidatedKeyDuringEncrypt_recoversOnceWithFreshKey() {
        String scope = "tg_13003";
        String uid = "tg:13003";
        long exp = System.currentTimeMillis() + 600_000L;
        final AtomicInteger cipherCalls = new AtomicInteger(0);
        EveSecureSessionStore.CipherProvider permanentlyInvalidatedOnce = transformation -> {
            if (cipherCalls.incrementAndGet() == 1) {
                throw new KeyPermanentlyInvalidatedException("synthetic permanent invalidation");
            }
            return Cipher.getInstance(transformation);
        };

        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider, (p, k, v) -> p.edit().putString(k, v).commit(), permanentlyInvalidatedOnce);
        assertTrue("Encrypt should invalidate confirmed dead key and retry once with fresh key",
                store.writeAndCleanLegacy(prefs, scope, new EveSecureSessionStore.SessionRecord("recovered.jwt", uid, exp)));
        assertEquals(1, keyProvider.invalidateCalls.get());
        assertEquals(2, keyProvider.getCalls.get());
        EveSecureSessionStore.SessionRecord loaded = store.readAndMigrate(
                prefs, scope, uid, System.currentTimeMillis(), 0L);
        assertNotNull(loaded);
        assertEquals("recovered.jwt", loaded.token);
    }

    @Test
    public void expiredAndMarginV3Records_behaveCorrectlyAndWriteGuardBlocksStaleGeneration() {
        String scope = "tg_14004";
        String uid = "tg:14004";
        long now = System.currentTimeMillis();
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);

        // Within refresh margin (TTL 30s, margin 120s): returns null so refresh runs, keeps v3 record.
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("soon.expire.jwt", uid, now + 30_000L)));
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 120_000L));
        assertTrue("Within-margin v3 record must stay on disk until truly expired",
                prefs.contains(EveSecureSessionStore.encKey(scope)));
        EveSecureSessionStore.SessionRecord stillUsable = store.readAndMigrate(prefs, scope, uid, now, 0L);
        assertNotNull(stillUsable);
        assertEquals("soon.expire.jwt", stillUsable.token);

        // Truly expired v3 record is deleted.
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("expired.jwt", uid, now - 1_000L)));
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // WriteGuard blocks persisting a stale token if account generation bumped mid-encryption.
        assertFalse(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("stale.jwt", uid, now + 600_000L),
                () -> false));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
    }

    @Test
    public void authManagerSave_accountSwitchDuringEncryption_dropsStaleTokenFromDiskAndMemory() {
        setRealTelegramAccount(0, 15005L, "Meera");

        String scope = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;
        EveAuthManager auth = EveAuthManager.getInstance();
        long capturedGen = auth.getAccountGeneration(0);

        EveSecureSessionStore.KeyProvider switchingProvider = new EveSecureSessionStore.KeyProvider() {
            @Override
            @Nullable
            public SecretKey getOrCreateKey() {
                // Simulate concurrent logout / account switch bumping generation during Keystore work.
                auth.bumpAccountGeneration(0);
                return keyProvider.getOrCreateKey();
            }

            @Override
            @NonNull
            public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
                return keyProvider.lookupExistingKey();
            }

            @Override
            public void invalidateKey() {
                keyProvider.invalidateKey();
            }
        };

        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(switchingProvider));
        EveBackendClient.StudentSessionResponse resp =
                new EveBackendClient.StudentSessionResponse(
                        "stale.race.jwt", "tg:15005", "15005", "Meera", exp, 600L);
        assertFalse(auth.saveStudentTokenRecordForIdentity(0, scope, "15005", capturedGen, resp));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
        assertNull(auth.readValidStudentTokenForIdentity(0, scope, "15005", 0L));
    }

    // =========================================================================
    // R8 — Four Mandatory Regression Tests
    // =========================================================================

    @Test
    public void logoutDuringMigration() throws Exception {
        setRealTelegramAccount(0, 21001L, "Riya");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:21001";
        long exp = System.currentTimeMillis() + 600_000L;

        prefs.edit()
                .putString("student_jwt_v2_" + scope, "legacy.migration.token")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();

        CountDownLatch persistPaused = new CountDownLatch(1);
        CountDownLatch resumePersist = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider, (p, k, v) -> {
            if (pausedOnce.compareAndSet(false, true)) {
                persistPaused.countDown();
                try {
                    if (!resumePersist.await(5, TimeUnit.SECONDS)) {
                        workerError.set(new AssertionError("Timed out waiting for resumePersist"));
                        return false;
                    }
                } catch (InterruptedException e) {
                    workerError.set(e);
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return p.edit().putString(k, v).commit();
        });

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);

        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            Future<String> migrationFuture = bg.submit(() ->
                    auth.readValidStudentTokenForIdentity(0, scope, "21001", 0L));
            awaitLatch(persistPaused, "persistPaused");

            // Complete logout while migration commit is paused mid-flight.
            CountDownLatch logoutDone = new CountDownLatch(1);
            AtomicBoolean logoutDurable = new AtomicBoolean(false);
            auth.signOutForTelegramLogoutWithStatus(0, durable -> {
                logoutDurable.set(durable);
                logoutDone.countDown();
            });
            assertFalse("Memory session must be cleared immediately on logout", auth.isSignedInAccount());

            // Resume the delayed migration commit.
            resumePersist.countDown();
            String migrationResult = migrationFuture.get(5, TimeUnit.SECONDS);
            assertNull("Delayed migration after logout must not return old token", migrationResult);

            // Drain async logout disk cleanup and main-looper callbacks.
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNull("Worker hook failed or timed out", workerError.get());
            awaitLatch(logoutDone, "logoutDone");
            assertTrue("Logout cleanup must report durable=true after commit", logoutDurable.get());

            assertFalse("Encrypted v3 must remain absent after delayed migration",
                    prefs.contains(EveSecureSessionStore.encKey(scope)));
            assertFalse("Legacy v2 must remain absent after logout",
                    prefs.contains("student_jwt_v2_" + scope));

            // Evict memory and reload with a clean store instance.
            auth.evictMemoryStateForTest(scope);
            assertNull("Cold reload must not resurrect logged-out session",
                    auth.readValidStudentTokenForIdentity(0, scope, "21001", 0L));
        } finally {
            resumePersist.countDown();
            bg.shutdownNow();
        }
    }

    @Test
    public void logoutAfterWriteGuard() throws Exception {
        setRealTelegramAccount(0, 22002L, "Dev");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;

        CountDownLatch persistPaused = new CountDownLatch(1);
        CountDownLatch resumePersist = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider, (p, k, v) -> {
            if (pausedOnce.compareAndSet(false, true)) {
                persistPaused.countDown();
                try {
                    if (!resumePersist.await(5, TimeUnit.SECONDS)) {
                        workerError.set(new AssertionError("Timed out waiting for resumePersist"));
                        return false;
                    }
                } catch (InterruptedException e) {
                    workerError.set(e);
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return p.edit().putString(k, v).commit();
        });

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);
        long gen = auth.getAccountGeneration(0);
        EveBackendClient.StudentSessionResponse resp = new EveBackendClient.StudentSessionResponse(
                "stale.after.guard.jwt", "tg:22002", "22002", "Dev", exp, 600L);

        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            // Identity/generation guard passes inside writeAndCleanLegacyDetailed, then pauses right before prefs commit.
            Future<EveAuthManager.SessionSaveResult> saveFuture = bg.submit(() ->
                    auth.saveStudentTokenRecordDetailed(0, scope, "22002", gen, resp));
            awaitLatch(persistPaused, "persistPaused");

            CountDownLatch logoutDone = new CountDownLatch(1);
            AtomicBoolean logoutDurable = new AtomicBoolean(false);
            auth.signOutForTelegramLogoutWithStatus(0, durable -> {
                logoutDurable.set(durable);
                logoutDone.countDown();
            });
            assertFalse("Memory must be logged out immediately", auth.isSignedInAccount());

            // Resume the stale save.
            resumePersist.countDown();
            assertEquals("Stale save after logout must be rejected",
                    EveAuthManager.SessionSaveResult.REJECTED_STALE_OR_INVALID,
                    saveFuture.get(5, TimeUnit.SECONDS));
            assertNull("Worker hook failed or timed out", workerError.get());
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            awaitLatch(logoutDone, "logoutDone");
            assertTrue("Logout cleanup must report durable=true", logoutDurable.get());

            assertFalse("Stale save must not restore disk v3",
                    prefs.contains(EveSecureSessionStore.encKey(scope)));
            assertFalse("Stale save must not restore memory signed-in state", auth.isSignedInAccount());

            // Evict memory and reload.
            auth.evictMemoryStateForTest(scope);
            assertNull("Cold reload must see no session",
                    auth.readValidStudentTokenForIdentity(0, scope, "22002", 0L));
        } finally {
            resumePersist.countDown();
            bg.shutdownNow();
        }
    }

    @Test
    public void refreshDuringMigration() throws Exception {
        setRealTelegramAccount(0, 23003L, "Ananya");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:23003";
        long now = System.currentTimeMillis();
        long oldExp = now + 300_000L;
        long newExp = now + 900_000L;

        prefs.edit()
                .putString("student_jwt_v2_" + scope, "old.legacy.v2.token")
                .putLong("student_jwt_exp_v2_" + scope, oldExp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();

        CountDownLatch migrationPaused = new CountDownLatch(1);
        CountDownLatch resumeMigration = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        EveSecureSessionStore.KeyProvider pauseDuringMigrationKey = new EveSecureSessionStore.KeyProvider() {
            @Override
            @Nullable
            public SecretKey getOrCreateKey() {
                if (pausedOnce.compareAndSet(false, true)) {
                    migrationPaused.countDown();
                    try {
                        if (!resumeMigration.await(5, TimeUnit.SECONDS)) {
                            workerError.set(new AssertionError("Timed out waiting for resumeMigration"));
                            return null;
                        }
                    } catch (InterruptedException e) {
                        workerError.set(e);
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                return keyProvider.getOrCreateKey();
            }

            @Override
            @NonNull
            public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
                return keyProvider.lookupExistingKey();
            }

            @Override
            public void refreshKeyHandle() {
                keyProvider.refreshKeyHandle();
            }

            @Override
            public void invalidateKey() {
                keyProvider.invalidateKey();
            }
        };

        EveSecureSessionStore store = new EveSecureSessionStore(pauseDuringMigrationKey);
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);
        long sameGen = auth.getAccountGeneration(0);

        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            // Start old legacy v2 migration and pause during encryption (before commitLock).
            Future<String> migrationFuture = bg.submit(() ->
                    auth.readValidStudentTokenForIdentity(0, scope, "23003", 0L));
            awaitLatch(migrationPaused, "migrationPaused");

            // Complete a newer valid refresh for the SAME owner and SAME generation.
            EveBackendClient.StudentSessionResponse refreshed = new EveBackendClient.StudentSessionResponse(
                    "new.refreshed.v3.token", uid, "23003", "Ananya", newExp, 900L);
            assertEquals(EveAuthManager.SessionSaveResult.DURABLE,
                    auth.saveStudentTokenRecordDetailed(0, scope, "23003", sameGen, refreshed));
            assertEquals("new.refreshed.v3.token",
                    auth.readValidStudentTokenForIdentity(0, scope, "23003", 0L));

            // Resume old migration — it MUST NOT overwrite the newer refreshed session.
            resumeMigration.countDown();
            String staleMigrationReturn = migrationFuture.get(5, TimeUnit.SECONDS);
            assertNull("Worker hook failed or timed out", workerError.get());
            assertNull("Superseded migration must yield to newer refresh", staleMigrationReturn);

            // Evict memory and cold reload with a brand-new store instance.
            auth.evictMemoryStateForTest(scope);
            auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));
            assertEquals("Newer refreshed session must survive memory eviction and cold reload",
                    "new.refreshed.v3.token",
                    auth.readValidStudentTokenForIdentity(0, scope, "23003", 0L));
        } finally {
            resumeMigration.countDown();
            bg.shutdownNow();
        }
    }

    @Test
    public void coldSignedInCheck() throws Exception {
        setRealTelegramAccount(0, 24004L, "Vikram");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:24004";
        long exp = System.currentTimeMillis() + 600_000L;

        prefs.edit()
                .putString("student_jwt_v2_" + scope, "cold.legacy.v2.token")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();

        AtomicInteger persistMainThreadCalls = new AtomicInteger(0);
        AtomicInteger persistBgCalls = new AtomicInteger(0);
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider, (p, k, v) -> {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                persistMainThreadCalls.incrementAndGet();
            } else {
                persistBgCalls.incrementAndGet();
            }
            return p.edit().putString(k, v).commit();
        });

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(store);

        // Call isSignedInAccount() on the main looper with cold memory cache and valid legacy v2.
        assertEquals(Looper.getMainLooper(), Looper.myLooper());
        boolean initialSignedIn = auth.isSignedInAccount();
        assertFalse("Cold memory cache returns false synchronously while hydration runs off-thread", initialSignedIn);
        assertEquals("KeyProvider must NEVER be called on the main looper", 0, keyProvider.mainThreadCalls.get());
        assertEquals("Persistence must NEVER execute on the main looper", 0, persistMainThreadCalls.get());

        // Drain off-thread hydration and main-looper notifications.
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("KeyProvider must have executed off the main looper", 0, keyProvider.mainThreadCalls.get());
        assertEquals("Persistence must have executed off the main looper", 0, persistMainThreadCalls.get());
        assertTrue("Background migration commit must have executed", persistBgCalls.get() > 0);
        assertTrue("isSignedInAccount() must return true once background hydration completes",
                auth.isSignedInAccount());
        assertTrue("Legacy v2 must have migrated to encrypted v3 off-thread",
                prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Legacy v2 must be removed after migration",
                prefs.contains("student_jwt_v2_" + scope));
    }

    // =========================================================================
    // R9 — Additional Unit & Integration Coverage
    // =========================================================================

    @Test
    public void expiryValidation_rejectsMissingZeroNegativeMalformedAndExpiredWhilePreservingMargin() {
        String scope = "tg_31001";
        String uid = "tg:31001";
        long now = 1_700_000_000_000L;
        long yearMs = 365L * 24L * 60L * 60L * 1000L;
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);

        // Direct expiration boundary helper checks.
        assertFalse(EveSecureSessionStore.SessionRecord.isValidExpiration(0L, now, 0L));
        assertFalse(EveSecureSessionStore.SessionRecord.isValidExpiration(-1L, now, 0L));
        assertFalse(EveSecureSessionStore.SessionRecord.isValidExpiration(Long.MIN_VALUE, now, 0L));
        assertFalse(EveSecureSessionStore.SessionRecord.isValidExpiration(now, now, 0L));
        assertTrue(EveSecureSessionStore.SessionRecord.isValidExpiration(now + 1L, now, 0L));
        assertTrue(EveSecureSessionStore.SessionRecord.isValidExpiration(Long.MAX_VALUE, now, 120_000L));
        assertFalse(EveSecureSessionStore.SessionRecord.isValidExpiration(50_000L, 1_000L, 120_000L));
        assertTrue(EveSecureSessionStore.SessionRecord.isValidExpiration(50_000L, 1_000L, -500L));

        // Legacy v2 with missing exp key -> rejected, cleaned, never migrated.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "no.exp.v2")
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // Legacy v2 with zero and negative exp -> rejected even +365d later, never migrated.
        for (long badExp : new long[] { 0L, -1000L, Long.MIN_VALUE }) {
            prefs.edit()
                    .putString("student_jwt_v2_" + scope, "bad.exp.v2")
                    .putLong("student_jwt_exp_v2_" + scope, badExp)
                    .putString("student_jwt_uid_v2_" + scope, uid)
                    .commit();
            assertNull(store.readAndMigrate(prefs, scope, uid, now + yearMs, 0L));
            assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
            assertFalse(prefs.contains("student_jwt_v2_" + scope));
        }

        // Legacy v2 with wrong type for exp -> handled safely without crashing or migrating.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "string.exp.v2")
                .putString("student_jwt_exp_v2_" + scope, "not-a-long")
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        assertNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // writeAndCleanLegacy rejects zero/negative expiry.
        assertFalse(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("zero.exp", uid, 0L)));
        assertFalse(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("neg.exp", uid, -5L)));

        // EveAuthManager rejects already-expired, zero, and negative expiry on save.
        setRealTelegramAccount(0, 31001L, "ExpiryUser");
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);
        long gen = auth.getAccountGeneration(0);
        for (long badExp : new long[] { 0L, -1L, System.currentTimeMillis() - 1_000L }) {
            EveBackendClient.StudentSessionResponse badResp = new EveBackendClient.StudentSessionResponse(
                    "bad.save.jwt", uid, "31001", "ExpiryUser", badExp, 0L);
            assertEquals(EveAuthManager.SessionSaveResult.REJECTED_STALE_OR_INVALID,
                    auth.saveStudentTokenRecordDetailed(0, scope, "31001", gen, badResp));
        }

        // Advancing clock +365 days invalidates a previously valid v3 session and cleans it.
        long validExp = now + 3_600_000L;
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("finite.v3.jwt", uid, validExp)));
        assertNotNull(store.readAndMigrate(prefs, scope, uid, now, 0L));
        assertNull(store.readAndMigrate(prefs, scope, uid, now + yearMs, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
    }

    @Test
    public void twoAccountsSharedProvider_ambiguousErrorsPreserveBothAccountsAndNeverDeleteAlias() {
        String scopeA = "tg_32001";
        String uidA = "tg:32001";
        String scopeB = "tg_32002";
        String uidB = "tg:32002";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        AtomicReference<Throwable> injectedCipherError = new AtomicReference<>();
        EveSecureSessionStore.CipherProvider flakyCipher = transformation -> {
            Throwable err = injectedCipherError.get();
            if (err instanceof GeneralSecurityException) {
                throw (GeneralSecurityException) err;
            }
            if (err instanceof RuntimeException) {
                throw (RuntimeException) err;
            }
            return Cipher.getInstance(transformation);
        };

        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider, (p, k, v) -> p.edit().putString(k, v).commit(), flakyCipher);
        assertTrue(store.writeAndCleanLegacy(prefs, scopeA, new EveSecureSessionStore.SessionRecord("tok_A", uidA, exp)));
        assertTrue(store.writeAndCleanLegacy(prefs, scopeB, new EveSecureSessionStore.SessionRecord("tok_B", uidB, exp)));

        // Ambiguous errors: ProviderException, InvalidKeyException, UnrecoverableKeyException.
        for (Throwable err : new Throwable[] {
                new ProviderException("simulated temporary provider failure"),
                new InvalidKeyException("simulated unusable key handle"),
                new UnrecoverableKeyException("simulated transient unrecoverable key"),
        }) {
            injectedCipherError.set(err);
            assertNull("Decrypt must fail closed during " + err.getClass().getSimpleName(),
                    store.readAndMigrate(prefs, scopeA, uidA, now, 0L));
            assertEquals("Shared alias must NEVER be deleted on " + err.getClass().getSimpleName(),
                    0, keyProvider.invalidateCalls.get());
            assertTrue("Account A ciphertext must be preserved", prefs.contains(EveSecureSessionStore.encKey(scopeA)));
            assertTrue("Account B ciphertext must be preserved", prefs.contains(EveSecureSessionStore.encKey(scopeB)));
        }

        // Encrypt failure with ambiguous InvalidKeyException must NOT delete shared alias either.
        injectedCipherError.set(new InvalidKeyException("transient encrypt handle issue"));
        assertEquals(EveSecureSessionStore.PersistResult.FAILED_KEYSTORE,
                store.writeAndCleanLegacyDetailed(
                        prefs, "tg_32003", new EveSecureSessionStore.SessionRecord("tok_C", "tg:32003", exp), -1L, null));
        assertEquals(0, keyProvider.invalidateCalls.get());

        // Recovery restores full readability for BOTH Account A and Account B.
        injectedCipherError.set(null);
        assertEquals("tok_A", store.readAndMigrate(prefs, scopeA, uidA, now, 0L).token);
        assertEquals("tok_B", store.readAndMigrate(prefs, scopeB, uidB, now, 0L).token);

        // Corrupt Account A record must NOT affect Account B or delete the shared alias.
        prefs.edit().putString(EveSecureSessionStore.encKey(scopeA), "v3:corrupt!!!").commit();
        assertNull(store.readAndMigrate(prefs, scopeA, uidA, now, 0L));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scopeA)));
        assertEquals(0, keyProvider.invalidateCalls.get());
        assertEquals("tok_B", store.readAndMigrate(prefs, scopeB, uidB, now, 0L).token);
    }

    @Test
    public void staleCachedKeyHandle_recoversOnSingleRefreshWithoutDeletingAlias() {
        String scope = "tg_33001";
        String uid = "tg:33001";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;
        AtomicInteger attempts = new AtomicInteger(0);
        EveSecureSessionStore.CipherProvider staleHandleOnce = transformation -> {
            if (attempts.incrementAndGet() == 1) {
                throw new InvalidKeyException("stale cached key handle");
            }
            return Cipher.getInstance(transformation);
        };

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(prefs, scope, new EveSecureSessionStore.SessionRecord("fresh.jwt", uid, exp)));

        EveSecureSessionStore reader = new EveSecureSessionStore(
                keyProvider, (p, k, v) -> p.edit().putString(k, v).commit(), staleHandleOnce);
        EveSecureSessionStore.SessionRecord recovered = reader.readAndMigrate(prefs, scope, uid, now, 0L);
        assertNotNull("Stale cached key handle should recover on single refresh", recovered);
        assertEquals("fresh.jwt", recovered.token);
        assertEquals(1, keyProvider.refreshHandleCalls.get());
        assertEquals(0, keyProvider.invalidateCalls.get());
    }

    @Test
    public void confirmedPermanentKeyInvalidationOnDecrypt_clearsScopeWithoutDowngrade() {
        String scope = "tg_34001";
        String uid = "tg:34001";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(prefs, scope, new EveSecureSessionStore.SessionRecord("dead.key.jwt", uid, exp)));
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "do.not.downgrade")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .putString("account_profile_json_" + scope, "{\"uid\":\"tg:34001\"}")
                .commit();

        EveSecureSessionStore.CipherProvider permanentlyInvalid = transformation -> {
            throw new KeyPermanentlyInvalidatedException("lock screen changed");
        };
        EveSecureSessionStore reader = new EveSecureSessionStore(
                keyProvider, (p, k, v) -> p.edit().putString(k, v).commit(), permanentlyInvalid);
        assertNull(reader.readAndMigrate(prefs, scope, uid, now, 0L));
        assertEquals(1, keyProvider.invalidateCalls.get());
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Must never downgrade v3 to plaintext v2", prefs.contains("student_jwt_v2_" + scope));
        assertNotNull("Profile metadata must remain intact", prefs.getString("account_profile_json_" + scope, null));
    }

    @Test
    public void delayedReadAfterLogout_neverRepublishesStaleMemoryToken() throws Exception {
        setRealTelegramAccount(0, 35001L, "Kabir");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:35001";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(prefs, scope, new EveSecureSessionStore.SessionRecord("stale.read.jwt", uid, exp)));

        CountDownLatch readPaused = new CountDownLatch(1);
        CountDownLatch resumeRead = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        EveSecureSessionStore.KeyProvider pauseLookup = new EveSecureSessionStore.KeyProvider() {
            @Override
            @Nullable
            public SecretKey getOrCreateKey() {
                return keyProvider.getOrCreateKey();
            }

            @Override
            @NonNull
            public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
                if (pausedOnce.compareAndSet(false, true)) {
                    readPaused.countDown();
                    try {
                        awaitLatch(resumeRead, "resumeRead");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return EveSecureSessionStore.KeyLookupResult.unavailable();
                    }
                }
                return keyProvider.lookupExistingKey();
            }

            @Override
            public void invalidateKey() {
                keyProvider.invalidateKey();
            }
        };

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(pauseLookup));

        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            Future<String> readFuture = bg.submit(() ->
                    auth.readValidStudentTokenForIdentity(0, scope, "35001", 0L));
            awaitLatch(readPaused, "readPaused");

            auth.signOutForTelegramLogout(0, null);
            resumeRead.countDown();
            assertNull("Delayed read completing after logout must return null",
                    readFuture.get(5, TimeUnit.SECONDS));

            auth.drainIoExecutorForTest();
            assertFalse("Memory session must remain logged out", auth.isSignedInAccount());
            assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        } finally {
            resumeRead.countDown();
            bg.shutdownNow();
        }
    }

    @Test
    public void accountSwitchABA_andDelayedLogoutCleanup_neverDeleteNewerReloginSession() throws Exception {
        setRealTelegramAccount(0, 36001L, "Alice");
        String scopeA = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);

        // Delayed logout cleanup captured at version 1 must NOT delete a newer re-login committed at version 2.
        assertTrue(store.writeAndCleanLegacy(prefs, scopeA, new EveSecureSessionStore.SessionRecord("alice.v1", "tg:36001", exp)));
        long logoutVersion = store.invalidateScope(scopeA);
        assertTrue(store.writeAndCleanLegacy(prefs, scopeA, new EveSecureSessionStore.SessionRecord("alice.relogin.v2", "tg:36001", exp)));
        assertTrue(store.clearScopeIfVersionMatches(prefs, scopeA, logoutVersion, "account_profile_json_" + scopeA));
        assertEquals("alice.relogin.v2", store.readAndMigrate(prefs, scopeA, "tg:36001", System.currentTimeMillis(), 0L).token);

        // A -> B -> A transition on slot 0 bumps generation strictly.
        keyProvider.mainThreadCalls.set(0);
        long genA1 = auth.getAccountGeneration(0);
        setRealTelegramAccount(0, 36002L, "Bob");
        auth.onActiveTelegramAccountChanged(0);
        assertNull("Account B must never see Account A's cached profile or token", auth.getCachedProfile());
        assertFalse(auth.isSignedInAccount());

        setRealTelegramAccount(0, 36001L, "Alice");
        auth.onActiveTelegramAccountChanged(0);
        long genA2 = auth.getAccountGeneration(0);
        assertTrue("A -> B -> A must strictly advance generation", genA2 > genA1);

        // Stale write from A1 must be rejected after A -> B -> A.
        EveBackendClient.StudentSessionResponse staleA1 = new EveBackendClient.StudentSessionResponse(
                "alice.stale.a1", "tg:36001", "36001", "Alice", exp, 600L);
        assertEquals(EveAuthManager.SessionSaveResult.REJECTED_STALE_OR_INVALID,
                auth.saveStudentTokenRecordDetailed(0, scopeA, "36001", genA1, staleA1));

        // Account switch on main looper must never invoke KeyProvider synchronously.
        assertEquals(0, keyProvider.mainThreadCalls.get());
        auth.drainIoExecutorForTest();
    }

    @Test
    public void simultaneousColdHydrations_deduplicateForSameOwner() throws Exception {
        setRealTelegramAccount(0, 37001L, "Neha");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:37001";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(prefs, scope, new EveSecureSessionStore.SessionRecord("hydrate.once.jwt", uid, exp)));
        keyProvider.lookupCalls.set(0);
        keyProvider.mainThreadCalls.set(0);

        CountDownLatch hydrationPaused = new CountDownLatch(1);
        CountDownLatch resumeHydration = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        EveSecureSessionStore.KeyProvider pausingProvider = new EveSecureSessionStore.KeyProvider() {
            @Override
            @Nullable
            public SecretKey getOrCreateKey() {
                return keyProvider.getOrCreateKey();
            }

            @Override
            @NonNull
            public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
                if (pausedOnce.compareAndSet(false, true)) {
                    hydrationPaused.countDown();
                    try {
                        awaitLatch(resumeHydration, "resumeHydration");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return EveSecureSessionStore.KeyLookupResult.unavailable();
                    }
                }
                return keyProvider.lookupExistingKey();
            }

            @Override
            public void refreshKeyHandle() {
                keyProvider.refreshKeyHandle();
            }

            @Override
            public void invalidateKey() {
                keyProvider.invalidateKey();
            }
        };

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(pausingProvider));

        try {
            // Trigger first cold hydration and wait until it is deterministically in flight.
            assertFalse(auth.isSignedInAccount());
            awaitLatch(hydrationPaused, "hydrationPaused");

            // While hydration #1 is paused, 9 more cold checks must stay false and deduplicate.
            for (int i = 0; i < 9; i++) {
                assertFalse(auth.isSignedInAccount());
            }
            assertEquals("Zero main-thread key lookups", 0, keyProvider.mainThreadCalls.get());

            resumeHydration.countDown();
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            assertEquals("Concurrent cold hydrations for same owner must deduplicate to a single Keystore lookup",
                    1, keyProvider.lookupCalls.get());
            assertTrue(auth.isSignedInAccount());
        } finally {
            resumeHydration.countDown();
        }
    }

    @Test
    public void algorithmUnavailableDuringDecrypt_preservesValidV3Ciphertext() {
        String scope = "tg_39001";
        String uid = "tg:39001";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("keep.on.jce.glitch", uid, exp)));

        for (GeneralSecurityException err : new GeneralSecurityException[] {
                new NoSuchAlgorithmException("simulated missing AES/GCM"),
                new NoSuchPaddingException("simulated missing NoPadding"),
                new NoSuchProviderException("simulated missing provider"),
        }) {
            EveSecureSessionStore flaky = new EveSecureSessionStore(
                    keyProvider,
                    (p, k, v) -> p.edit().putString(k, v).commit(),
                    transformation -> {
                        throw err;
                    });
            EveSecureSessionStore.ReadOutcome outcome =
                    flaky.readAndMigrateOutcome(prefs, scope, uid, now, 0L, null);
            assertEquals(EveSecureSessionStore.ReadStatus.KEY_UNAVAILABLE, outcome.status);
            assertNull(outcome.record);
            assertTrue("Provider/algorithm error must NOT delete valid v3 ciphertext",
                    prefs.contains(EveSecureSessionStore.encKey(scope)));
        }

        EveSecureSessionStore.SessionRecord recovered = writer.readAndMigrate(prefs, scope, uid, now, 0L);
        assertNotNull(recovered);
        assertEquals("keep.on.jce.glitch", recovered.token);
    }

    @Test
    public void nonInvalidationGuardTripDuringCommit_restoresPreviousValidV3AndClearAllRespectsOtherScopes() {
        String scopeA = "tg_39002";
        String uidA = "tg:39002";
        String scopeB = "tg_39003";
        String uidB = "tg:39003";
        long now = System.currentTimeMillis();
        long exp = now + 600_000L;

        EveSecureSessionStore writer = new EveSecureSessionStore(keyProvider);
        assertTrue(writer.writeAndCleanLegacy(
                prefs, scopeA, new EveSecureSessionStore.SessionRecord("old.valid.A", uidA, exp)));

        AtomicBoolean guardAllowed = new AtomicBoolean(true);
        EveSecureSessionStore switchingStore = new EveSecureSessionStore(keyProvider, (p, k, v) -> {
            boolean ok = p.edit().putString(k, v).commit();
            // Simulate non-logout A->B switch occurring mid-commit (guard goes false without invalidating A).
            guardAllowed.set(false);
            return ok;
        });
        EveSecureSessionStore.WriteOutcome writeOutcome = switchingStore.writeAndCleanLegacyOutcome(
                prefs,
                scopeA,
                new EveSecureSessionStore.SessionRecord("new.stale.A", uidA, exp + 60_000L),
                -1L,
                guardAllowed::get);
        assertEquals(EveSecureSessionStore.PersistResult.REJECTED_STALE, writeOutcome.result);
        EveSecureSessionStore.SessionRecord preserved = writer.readAndMigrate(prefs, scopeA, uidA, now, 0L);
        assertNotNull("Non-logout rollback must preserve prior valid v3 record", preserved);
        assertEquals("old.valid.A", preserved.token);

        // clearAllIfUnchanged must abort if an unrelated scope B commits a newer session after snapshot.
        Map<String, Long> snapshot = writer.snapshotScopeVersions();
        assertTrue(writer.writeAndCleanLegacy(
                prefs, scopeB, new EveSecureSessionStore.SessionRecord("new.login.B", uidB, exp)));
        assertFalse(writer.clearAllIfUnchanged(prefs, snapshot));
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(scopeA)));
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(scopeB)));
    }

    @Test
    public void failedEncryptedCommit_neverReportsDurableSuccessAndPreservesLegacyV2() {
        setRealTelegramAccount(0, 38001L, "Karan");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:38001";
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore failingStore = new EveSecureSessionStore(keyProvider, (p, k, v) -> false);
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(failingStore);
        long gen = auth.getAccountGeneration(0);

        EveBackendClient.StudentSessionResponse resp = new EveBackendClient.StudentSessionResponse(
                "not.durable.jwt", uid, "38001", "Karan", exp, 600L);
        assertEquals(EveAuthManager.SessionSaveResult.MEMORY_ONLY_NOT_DURABLE,
                auth.saveStudentTokenRecordDetailed(0, scope, "38001", gen, resp));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Must never fall back to new plaintext v2", prefs.contains("student_jwt_v2_" + scope));

        // Legacy v2 stays intact when migration commit fails.
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "keep.me.v2")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();
        EveSecureSessionStore.SessionRecord kept = failingStore.readAndMigrate(
                prefs, scope, uid, System.currentTimeMillis(), 0L);
        assertNotNull(kept);
        assertEquals("keep.me.v2", kept.token);
        assertTrue(prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));
    }

    @Test
    public void postLogoutPreCleanupV2_fencesMigrationAndDeletesOutgoingRecord() throws Exception {
        setRealTelegramAccount(0, 41001L, "LogoutFence");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:41001";
        long exp = System.currentTimeMillis() + 600_000L;

        prefs.edit()
                .putString("student_jwt_v2_" + scope, "stale.v2.token")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));

        java.lang.reflect.Field field = EveAuthManager.class.getDeclaredField("ioExecutor");
        field.setAccessible(true);
        ExecutorService io = (ExecutorService) field.get(auth);
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> workerErr = new AtomicReference<>();
        io.execute(() -> {
            busy.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    workerErr.set(new AssertionError("Timed out holding ioExecutor"));
                }
            } catch (InterruptedException e) {
                workerErr.set(e);
            }
        });
        awaitLatch(busy, "busy");

        CountDownLatch logoutDone = new CountDownLatch(1);
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            auth.signOutForTelegramLogout(0, logoutDone::countDown);
            Future<String> reread = reader.submit(() -> auth.getCachedStudentTokenSync(0));
            assertNull("Read starting after logout before cleanup must not return outgoing v2 token",
                    reread.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            reader.shutdownNow();
        }
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(workerErr.get());
        awaitLatch(logoutDone, "logoutDone");
        assertFalse("Cleanup must remove any v3 record", prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Cleanup must remove legacy v2 record", prefs.contains("student_jwt_v2_" + scope));

        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));
        assertNull(auth.readValidStudentTokenForIdentity(0, scope, "41001", 0L));
    }

    @Test
    public void freshSaveStartsWhenMigrationIsAtCommit_succeedsAndSupersedesMigration() throws Exception {
        setRealTelegramAccount(0, 41002L, "FreshOverlap");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:41002";
        long exp = System.currentTimeMillis() + 600_000L;

        prefs.edit()
                .putString("student_jwt_v2_" + scope, "old.v2.fixture")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, uid)
                .commit();

        CountDownLatch atCommit = new CountDownLatch(1);
        CountDownLatch releaseCommit = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        AtomicBoolean hookTimedOut = new AtomicBoolean(false);
        AtomicInteger keyCalls = new AtomicInteger(0);
        EveSecureSessionStore.KeyProvider signalingKey = new EveSecureSessionStore.KeyProvider() {
            @Override
            @Nullable
            public SecretKey getOrCreateKey() {
                if (keyCalls.incrementAndGet() == 2) {
                    releaseCommit.countDown();
                }
                return keyProvider.getOrCreateKey();
            }

            @Override
            @NonNull
            public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
                return keyProvider.lookupExistingKey();
            }

            @Override
            public void invalidateKey() {
                keyProvider.invalidateKey();
            }
        };
        EveSecureSessionStore store = new EveSecureSessionStore(signalingKey, (p, k, v) -> {
            if (pausedOnce.compareAndSet(false, true)) {
                atCommit.countDown();
                try {
                    if (!releaseCommit.await(10, TimeUnit.SECONDS)) {
                        hookTimedOut.set(true);
                        throw new AssertionError("releaseCommit timeout");
                    }
                } catch (InterruptedException e) {
                    hookTimedOut.set(true);
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            return p.edit().putString(k, v).commit();
        });

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(store);
        long gen = auth.getAccountGeneration(0);

        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            Future<String> migration = bg.submit(() -> auth.readValidStudentTokenForIdentity(0, scope, "41002", 0L));
            awaitLatch(atCommit, "atCommit");
            EveBackendClient.StudentSessionResponse fresh = new EveBackendClient.StudentSessionResponse(
                    "latest.v3.token", uid, "41002", "FreshOverlap", exp + 60_000L, 660L);
            assertEquals(EveAuthManager.SessionSaveResult.DURABLE,
                    auth.saveStudentTokenRecordDetailed(0, scope, "41002", gen, fresh));
            migration.get(5, TimeUnit.SECONDS);
            assertFalse("Commit hook must not time out", hookTimedOut.get());
        } finally {
            releaseCommit.countDown();
            bg.shutdownNow();
        }
        auth.evictMemoryStateForTest(scope);
        assertEquals("latest.v3.token", auth.readValidStudentTokenForIdentity(0, scope, "41002", 0L));
    }

    @Test
    public void lateKeyOutage_neverOverwritesNewerSessionInMemoryOrOnDisk() throws Exception {
        setRealTelegramAccount(0, 41003L, "LateOutage");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:41003";
        long exp = System.currentTimeMillis() + 600_000L;

        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicBoolean hookTimedOut = new AtomicBoolean(false);
        EveSecureSessionStore.KeyProvider flakyKey = new EveSecureSessionStore.KeyProvider() {
            @Override
            @Nullable
            public SecretKey getOrCreateKey() {
                if (first.compareAndSet(true, false)) {
                    paused.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) {
                            hookTimedOut.set(true);
                            return null;
                        }
                    } catch (InterruptedException e) {
                        hookTimedOut.set(true);
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    return null;
                }
                return keyProvider.getOrCreateKey();
            }

            @Override
            @NonNull
            public EveSecureSessionStore.KeyLookupResult lookupExistingKey() {
                return keyProvider.lookupExistingKey();
            }

            @Override
            public void invalidateKey() {
                keyProvider.invalidateKey();
            }
        };

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(flakyKey));
        long gen = auth.getAccountGeneration(0);

        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            EveBackendClient.StudentSessionResponse oldResp = new EveBackendClient.StudentSessionResponse(
                    "old.token", uid, "41003", "LateOutage", exp, 600L);
            EveBackendClient.StudentSessionResponse newResp = new EveBackendClient.StudentSessionResponse(
                    "new.token", uid, "41003", "LateOutage", exp + 60_000L, 660L);
            Future<EveAuthManager.SessionSaveResult> pending = bg.submit(
                    () -> auth.saveStudentTokenRecordDetailed(0, scope, "41003", gen, oldResp));
            awaitLatch(paused, "paused");
            assertEquals(EveAuthManager.SessionSaveResult.DURABLE,
                    auth.saveStudentTokenRecordDetailed(0, scope, "41003", gen, newResp));
            resume.countDown();
            assertEquals(EveAuthManager.SessionSaveResult.REJECTED_STALE_OR_INVALID,
                    pending.get(5, TimeUnit.SECONDS));
            assertFalse("Key hook must not time out", hookTimedOut.get());
        } finally {
            resume.countDown();
            bg.shutdownNow();
        }
        assertEquals("new.token", auth.readValidStudentTokenForIdentity(0, scope, "41003", 0L));
        auth.evictMemoryStateForTest(scope);
        assertEquals("new.token", auth.readValidStudentTokenForIdentity(0, scope, "41003", 0L));
    }

    @Test
    public void secondAccountAfterSelectedSignout_remainsReadableOnSameStore() throws Exception {
        setRealTelegramAccount(0, 41004L, "First");
        setRealTelegramAccount(1, 41005L, "Second");
        UserConfig.selectedAccount = 0;
        String scopeB = EveAuthManager.resolveAccountScopeKey(1);
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeB, new EveSecureSessionStore.SessionRecord("second.jwt", "tg:41005", exp)));
        assertEquals("second.jwt", auth.readValidStudentTokenForIdentity(1, scopeB, "41005", 0L));

        java.lang.reflect.Method clear =
                EveAuthManager.class.getDeclaredMethod("clearCachedProfile", boolean.class);
        clear.setAccessible(true);
        clear.invoke(auth, true);
        auth.drainIoExecutorForTest();

        assertTrue(prefs.contains(EveSecureSessionStore.encKey(scopeB)));
        assertEquals("Account B must stay readable on the same store after Account A cleanup",
                "second.jwt", auth.readValidStudentTokenForIdentity(1, scopeB, "41005", 0L));
    }

    @Test
    public void queuedHydrationCallbackAfterLogout_neverDeliversSignedInTrue() throws Exception {
        setRealTelegramAccount(0, 41006L, "Queued");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "queued.v2")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, "tg:41006")
                .commit();

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));

        java.util.List<Boolean> events = new java.util.ArrayList<>();
        EveAuthManager.SessionListener listener =
                (authenticated, profile, state, diagnostic) -> events.add(authenticated);
        auth.addSessionListener(listener);
        try {
            auth.isSignedInAccount();
            auth.drainIoExecutorForTest();
            assertTrue(auth.isSignedInAccount());
            assertTrue(events.isEmpty());
            auth.signOutForTelegramLogout(0, null);
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("Queued authenticated event must not be delivered after logout",
                    events.contains(Boolean.TRUE));
        } finally {
            auth.removeSessionListener(listener);
        }
    }

    @Test
    public void v2RetryAfterBackoff_migratesPlaintextAndRemovesLegacyAfterRecovery() throws Exception {
        setRealTelegramAccount(0, 41007L, "RetryV2");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;
        prefs.edit()
                .putString("student_jwt_v2_" + scope, "retry.v2.token")
                .putLong("student_jwt_exp_v2_" + scope, exp)
                .putString("student_jwt_uid_v2_" + scope, "tg:41007")
                .commit();

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));

        keyProvider.unavailable = true;
        auth.isSignedInAccount();
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Legacy v2 must remain intact while Keystore is down",
                prefs.contains("student_jwt_v2_" + scope));
        assertFalse(prefs.contains(EveSecureSessionStore.encKey(scope)));

        keyProvider.unavailable = false;
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6));
        assertTrue(auth.isSignedInAccount());
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue("Legacy v2 must migrate to encrypted v3 after Keystore recovery and backoff",
                prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertFalse("Legacy v2 plaintext must be removed after durable v3 commit",
                prefs.contains("student_jwt_v2_" + scope));
    }

    @Test
    public void failedLogoutCleanup_writesDurableMarker_blocksColdRestartAndPreservesOtherAccount() throws Exception {
        setRealTelegramAccount(0, 42001L, "FailCleanA");
        setRealTelegramAccount(1, 42002L, "KeepB");
        UserConfig.selectedAccount = 0;
        String scopeA = EveAuthManager.resolveAccountScopeKey(0);
        String scopeB = EveAuthManager.resolveAccountScopeKey(1);
        long exp = System.currentTimeMillis() + 600_000L;

        AtomicBoolean failRemove = new AtomicBoolean(true);
        EveSecureSessionStore store = new EveSecureSessionStore(
                keyProvider,
                (p, k, v) -> p.edit().putString(k, v).commit(),
                javax.crypto.Cipher::getInstance,
                (p, s, extras) -> {
                    if (failRemove.get()) {
                        return false;
                    }
                    SharedPreferences.Editor ed = p.edit();
                    EveSecureSessionStore.clearScope(ed, s);
                    if (extras != null) {
                        for (String e : extras) {
                            if (e != null && !e.isEmpty()) ed.remove(e);
                        }
                    }
                    return ed.commit();
                });

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scopeA);
        auth.evictMemoryStateForTest(scopeB);
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeA, new EveSecureSessionStore.SessionRecord("a.secret.jwt", "tg:42001", exp)));
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeB, new EveSecureSessionStore.SessionRecord("b.keep.jwt", "tg:42002", exp)));
        prefs.edit().putString("pending_delete_cleanup_v1_keep", "keep-me").commit();

        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean reportedDurable = new AtomicBoolean(true);
        auth.signOutForTelegramLogoutWithStatus(0, durable -> {
            reportedDurable.set(durable);
            done.countDown();
        });
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        awaitLatch(done, "done");

        assertFalse("Failed persistent cleanup must report durable=false", reportedDurable.get());
        assertTrue("Fallback pending_logout_v1_ marker must be persisted on failed cleanup",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, scopeA));
        assertFalse("Account B must never receive Account A's pending_logout marker",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, scopeB));

        // Simulate process death / cold restart with a brand-new store instance.
        failRemove.set(false);
        auth.evictMemoryStateForTest(scopeA);
        auth.evictMemoryStateForTest(scopeB);
        EveSecureSessionStore freshProcessStore = new EveSecureSessionStore(keyProvider);
        auth.setSecureSessionStoreForTest(freshProcessStore);

        assertNull("Cold restart after failed cleanup must NOT resurrect logged-out Account A",
                auth.readValidStudentTokenForIdentity(0, scopeA, "42001", 0L));
        assertFalse("Cold restart retry must remove stale ciphertext for Account A",
                prefs.contains(EveSecureSessionStore.encKey(scopeA)));
        assertFalse("Cold restart retry must clear pending_logout_v1_ marker after cleanup succeeds",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, scopeA));
        assertEquals("Unrelated Account B must stay intact and readable",
                "b.keep.jwt", auth.readValidStudentTokenForIdentity(1, scopeB, "42002", 0L));
        assertEquals("keep-me", prefs.getString("pending_delete_cleanup_v1_keep", null));
    }

    @Test
    public void immediateSameAccountRelogin_afterDurableAndFailedLogout_survivesColdReload() throws Exception {
        setRealTelegramAccount(0, 42003L, "ReloginUser");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:42003";
        long exp = System.currentTimeMillis() + 600_000L;

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("first.session", uid, exp)));

        // Durable logout -> immediate relogin on same account.
        CountDownLatch logoutDone = new CountDownLatch(1);
        AtomicBoolean durableFlag = new AtomicBoolean(false);
        auth.signOutForTelegramLogoutWithStatus(0, durable -> {
            durableFlag.set(durable);
            logoutDone.countDown();
        });
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        awaitLatch(logoutDone, "logoutDone");
        assertTrue(durableFlag.get());

        setRealTelegramAccount(0, 42003L, "ReloginUser");
        long newGen = auth.getAccountGeneration(0);
        EveBackendClient.StudentSessionResponse relogin = new EveBackendClient.StudentSessionResponse(
                "relogin.durable.v3", uid, "42003", "ReloginUser", exp + 60_000L, 660L);
        assertEquals(EveAuthManager.SessionSaveResult.DURABLE,
                auth.saveStudentTokenRecordDetailed(0, scope, "42003", newGen, relogin));

        // Simulate a stale pending_logout_v1_ marker followed by fresh durable login.
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(scope), System.currentTimeMillis()).commit();
        EveBackendClient.StudentSessionResponse reloginAfterMarker = new EveBackendClient.StudentSessionResponse(
                "relogin.cleared.marker", uid, "42003", "ReloginUser", exp + 120_000L, 720L);
        assertEquals(EveAuthManager.SessionSaveResult.DURABLE,
                auth.saveStudentTokenRecordDetailed(0, scope, "42003", newGen, reloginAfterMarker));
        assertFalse("Fresh durable login must clear pending_logout_v1_ marker",
                EveSecureSessionStore.hasPendingLogoutMarker(prefs, scope));

        auth.evictMemoryStateForTest(scope);
        auth.setSecureSessionStoreForTest(new EveSecureSessionStore(keyProvider));
        assertEquals("relogin.cleared.marker", auth.readValidStudentTokenForIdentity(0, scope, "42003", 0L));
    }

    @Test
    public void memoryOnlyReloginDuringKeystoreOutage_keepsRamTokenAndClearsOutgoingDiskRecord() throws Exception {
        setRealTelegramAccount(0, 42004L, "MemRelogin");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        String uid = "tg:42004";
        long exp = System.currentTimeMillis() + 600_000L;

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("outgoing.disk.v3", uid, exp)));

        java.lang.reflect.Field field = EveAuthManager.class.getDeclaredField("ioExecutor");
        field.setAccessible(true);
        ExecutorService io = (ExecutorService) field.get(auth);
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> workerErr = new AtomicReference<>();
        io.execute(() -> {
            busy.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    workerErr.set(new AssertionError("Timed out holding ioExecutor"));
                }
            } catch (InterruptedException e) {
                workerErr.set(e);
            }
        });
        awaitLatch(busy, "busy");

        CountDownLatch logoutDone = new CountDownLatch(1);
        AtomicBoolean logoutDurable = new AtomicBoolean(false);
        try {
            auth.signOutForTelegramLogoutWithStatus(0, durable -> {
                logoutDurable.set(durable);
                logoutDone.countDown();
            });
            // Immediate relogin while Keystore is unavailable (memory-only).
            setRealTelegramAccount(0, 42004L, "MemRelogin");
            long gen2 = auth.getAccountGeneration(0);
            keyProvider.unavailable = true;
            EveBackendClient.StudentSessionResponse fresh = new EveBackendClient.StudentSessionResponse(
                    "fresh.mem.only", uid, "42004", "MemRelogin", exp + 60_000L, 660L);
            assertEquals(EveAuthManager.SessionSaveResult.MEMORY_ONLY_NOT_DURABLE,
                    auth.saveStudentTokenRecordDetailed(0, scope, "42004", gen2, fresh));
        } finally {
            release.countDown();
        }
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(workerErr.get());
        awaitLatch(logoutDone, "logoutDone");
        assertTrue("Queued logout must still remove outgoing disk token", logoutDurable.get());
        assertFalse("Outgoing disk v3 must be removed by queued cleanup",
                prefs.contains(EveSecureSessionStore.encKey(scope)));
        assertEquals("Memory-only relogin token must stay valid in RAM",
                "fresh.mem.only", auth.readValidStudentTokenForIdentity(0, scope, "42004", 0L));
    }

    @Test
    public void v3RetryAfterBackoff_recoversWithoutErasingCiphertextOrWritingPlaintext() throws Exception {
        setRealTelegramAccount(0, 42005L, "RetryV3");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        long exp = System.currentTimeMillis() + 600_000L;

        EveAuthManager auth = EveAuthManager.getInstance();
        auth.evictMemoryStateForTest(scope);
        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        auth.setSecureSessionStoreForTest(store);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scope, new EveSecureSessionStore.SessionRecord("durable.v3.jwt", "tg:42005", exp)));

        keyProvider.lookupCalls.set(0);
        keyProvider.unavailable = true;
        assertFalse(auth.isSignedInAccount());
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        int firstLookups = keyProvider.lookupCalls.get();
        assertTrue(firstLookups > 0);
        assertTrue(prefs.contains(EveSecureSessionStore.encKey(scope)));

        // Within backoff window, no duplicate Keystore lookup runs.
        keyProvider.unavailable = false;
        assertFalse(auth.isSignedInAccount());
        auth.drainIoExecutorForTest();
        assertEquals(firstLookups, keyProvider.lookupCalls.get());

        // After backoff expires, off-thread hydration recovers cleanly.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6));
        assertFalse(auth.isSignedInAccount());
        auth.drainIoExecutorForTest();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(keyProvider.lookupCalls.get() > firstLookups);
        assertTrue(auth.isSignedInAccount());
        assertEquals("durable.v3.jwt", auth.readValidStudentTokenForIdentity(0, scope, "42005", 0L));
        assertFalse(prefs.contains("student_jwt_v2_" + scope));
    }

    @Test
    public void firebaseLoadingVsInitializedSignedOut_distinguishesBoundProfileState() throws Exception {
        setRealTelegramAccount(0, 42006L, "BoundAdmin");
        String scope = EveAuthManager.resolveAccountScopeKey(0);
        EveTelegramSessionManager.getInstance().bindEmailToAccountIfReal(0, "bound@example.com");
        EveUserProfile adminProfile = new EveUserProfile(
                "adm-42006", "EV-A1", "Bound Admin", "bound@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, true, "badmin", "General", "", "", "",
                1L, 1L, 1L, true);

        EveAuthManager auth = EveAuthManager.getInstance();
        java.lang.reflect.Field initF = EveAuthManager.class.getDeclaredField("initialized");
        initF.setAccessible(true);
        java.lang.reflect.Field fbF = EveAuthManager.class.getDeclaredField("firebaseAuth");
        fbF.setAccessible(true);
        java.lang.reflect.Field acctCacheF = EveAuthManager.class.getDeclaredField("accountProfileCache");
        acctCacheF.setAccessible(true);
        boolean prevInit = initF.getBoolean(auth);
        Object prevFb = fbF.get(auth);
        @SuppressWarnings("unchecked")
        Map<String, EveUserProfile> acctCache = (Map<String, EveUserProfile>) acctCacheF.get(auth);

        com.google.firebase.FirebaseApp syntheticApp = null;
        try {
            acctCache.put(scope, adminProfile);
            // Case 1: Firebase not yet initialized (loading state) preserves bound cached profile.
            initF.setBoolean(auth, false);
            fbF.set(auth, null);
            assertNotNull("Loading state must keep bound profile visible", auth.getCachedProfile());
            assertTrue(auth.isSignedInAccount());
            assertFalse("Must never claim Firebase verified before initialization",
                    auth.isGoogleSignedInGloballyMemoryOnly());

            // Case 2: Firebase initialized with null currentUser (signed out) must NOT expose cached admin profile.
            com.google.firebase.FirebaseOptions opts = new com.google.firebase.FirebaseOptions.Builder()
                    .setApplicationId("1:123456789:android:synthetic0001")
                    .setApiKey("synthetic-unit-test-only-not-a-key")
                    .setProjectId("synthetic-eve-unit-test")
                    .build();
            syntheticApp = com.google.firebase.FirebaseApp.initializeApp(
                    ApplicationLoader.applicationContext, opts, "eve_test_fb_" + System.nanoTime());
            com.google.firebase.auth.FirebaseAuth realSignedOutFb =
                    com.google.firebase.auth.FirebaseAuth.getInstance(syntheticApp);
            assertNull(realSignedOutFb.getCurrentUser());
            initF.setBoolean(auth, true);
            fbF.set(auth, realSignedOutFb);
            assertNull("Initialized signed-out Firebase must hide stale admin profile", auth.getCachedProfile());
            assertFalse(auth.isSignedInAccount());
        } finally {
            EveTelegramSessionManager.getInstance().clearBoundEmailForAccount(0);
            acctCache.remove(scope);
            initF.setBoolean(auth, prevInit);
            fbF.set(auth, prevFb);
            if (syntheticApp != null) {
                syntheticApp.delete();
            }
        }
    }

    @Test
    public void deviceAdminScan_deduplicatesOffThread_recoversAfterBackoff_andCancelsOnSwitch() throws Exception {
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.resetDeviceAdminScanForTest();

        EveUserProfile adminProfile = new EveUserProfile(
                "adm-scan", "EV-S1", "Scan Admin", "scan@eve.app", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, true, "scanadm", "General", "", "", "",
                1L, 1L, 1L, true);
        prefs.edit().putString("account_profile_json_tg_42007", adminProfile.toJson().toString()).commit();

        AtomicInteger mainThreadGetAllCalls = new AtomicInteger(0);
        AtomicInteger bgGetAllCalls = new AtomicInteger(0);
        final SharedPreferences delegatePrefs = prefs;
        final SharedPreferences countingPrefs = (SharedPreferences) java.lang.reflect.Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    if ("getAll".equals(method.getName())) {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            mainThreadGetAllCalls.incrementAndGet();
                        } else {
                            bgGetAllCalls.incrementAndGet();
                        }
                    }
                    return method.invoke(delegatePrefs, args);
                });
        Context savedCtx = ApplicationLoader.applicationContext;
        Context countingCtx = new android.content.ContextWrapper(savedCtx) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                if (PREFS_NAME.equals(name)) {
                    return countingPrefs;
                }
                return super.getSharedPreferences(name, mode);
            }
        };

        java.util.List<Boolean> updates = new java.util.ArrayList<>();
        EveAuthManager.DeviceAdminStateListener listener = updates::add;
        auth.addDeviceAdminStateListener(listener);
        try {
            // 1. Transient null applicationContext must back off instead of permanently suppressing discovery.
            try {
                ApplicationLoader.applicationContext = null;
                assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
                auth.drainIoExecutorForTest();
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertTrue(updates.isEmpty());
                assertEquals(1, auth.getDeviceAdminScanCountForTest());
            } finally {
                ApplicationLoader.applicationContext = countingCtx;
            }

            // Before backoff elapses, repeated calls do not launch a duplicate scan.
            assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
            auth.drainIoExecutorForTest();
            assertEquals(1, auth.getDeviceAdminScanCountForTest());

            // 2. Advance past backoff with a deterministic latch holding the worker inside the scan.
            CountDownLatch scanEntered = new CountDownLatch(1);
            CountDownLatch releaseScan = new CountDownLatch(1);
            auth.setDeviceAdminScanHookForTest(() -> {
                scanEntered.countDown();
                try {
                    assertTrue("Timed out waiting to release admin scan",
                            releaseScan.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });

            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6));
            try {
                assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
                assertTrue("Worker scan must enter hook off the main thread", scanEntered.await(5, TimeUnit.SECONDS));
                assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
                assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
                assertEquals("Main thread must never enumerate SharedPreferences", 0, mainThreadGetAllCalls.get());
            } finally {
                releaseScan.countDown();
            }
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("Exactly one scan may execute for concurrent requests", 2, auth.getDeviceAdminScanCountForTest());
            assertEquals("Worker thread must execute getAll() exactly once", 1, bgGetAllCalls.get());
            assertEquals("Main thread must never enumerate SharedPreferences", 0, mainThreadGetAllCalls.get());
            assertEquals("Listener must receive exactly one transition to true",
                    java.util.Collections.singletonList(Boolean.TRUE), updates);
            assertTrue(auth.hasAnyVerifiedAdminProfileOnDevice());

            // Completed scan must not re-run on repeated checks.
            assertTrue(auth.hasAnyVerifiedAdminProfileOnDevice());
            auth.drainIoExecutorForTest();
            assertEquals(2, auth.getDeviceAdminScanCountForTest());

            // 3. Fast background completion without a blocking hook is supported.
            auth.resetDeviceAdminScanForTest();
            updates.clear();
            auth.hasAnyVerifiedAdminProfileOnDevice();
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(auth.hasAnyVerifiedAdminProfileOnDevice());
            assertEquals(java.util.Collections.singletonList(Boolean.TRUE), updates);
            assertEquals(1, auth.getDeviceAdminScanCountForTest());

            // 4. Destroyed EveMaintenanceFragment must never receive a listener callback.
            auth.resetDeviceAdminScanForTest();
            updates.clear();
            org.telegram.ui.eve.auth.EveMaintenanceFragment fragment =
                    new org.telegram.ui.eve.auth.EveMaintenanceFragment(
                            "Maintenance", "Soon", "info", "", "", null);
            assertTrue(fragment.onFragmentCreate());
            fragment.createView(countingCtx);
            java.lang.reflect.Field switchBtnField =
                    org.telegram.ui.eve.auth.EveMaintenanceFragment.class.getDeclaredField("switchAccountButton");
            switchBtnField.setAccessible(true);
            android.widget.TextView switchBtn = (android.widget.TextView) switchBtnField.get(fragment);
            assertEquals(android.view.View.GONE, switchBtn.getVisibility());
            fragment.onFragmentDestroy();
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("Destroyed fragment must not mutate UI on late scan completion",
                    android.view.View.GONE, switchBtn.getVisibility());

            // 5. Account switch mid-scan invalidates stale result and emits no transition.
            auth.resetDeviceAdminScanForTest();
            updates.clear();
            CountDownLatch cancelEntered = new CountDownLatch(1);
            CountDownLatch cancelRelease = new CountDownLatch(1);
            auth.setDeviceAdminScanHookForTest(() -> {
                cancelEntered.countDown();
                try {
                    assertTrue("Timed out waiting to release cancelled scan",
                            cancelRelease.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
            try {
                assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
                assertTrue("Cancelled scan must start before switch", cancelEntered.await(5, TimeUnit.SECONDS));
                setRealTelegramAccount(0, 42008L, "Student");
                prefs.edit().remove("account_profile_json_tg_42007").commit();
                auth.onActiveTelegramAccountChanged(0);
            } finally {
                cancelRelease.countDown();
            }
            auth.drainIoExecutorForTest();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue("Cancelled scan must not deliver stale true transition", updates.isEmpty());
            assertFalse(auth.hasAnyVerifiedAdminProfileOnDevice());
            assertEquals("Main thread must never enumerate SharedPreferences", 0, mainThreadGetAllCalls.get());
        } finally {
            ApplicationLoader.applicationContext = savedCtx;
            auth.removeDeviceAdminStateListener(listener);
            prefs.edit().remove("account_profile_json_tg_42007").commit();
            auth.resetDeviceAdminScanForTest();
        }
    }

    @Test
    public void accountSwitchABA_withPendingLogoutMarkerOnA_keepsBReadable() throws Exception {
        setRealTelegramAccount(0, 42009L, "A");
        setRealTelegramAccount(1, 42010L, "B");
        String scopeA = EveAuthManager.resolveAccountScopeKey(0);
        String scopeB = EveAuthManager.resolveAccountScopeKey(1);
        long exp = System.currentTimeMillis() + 600_000L;

        EveSecureSessionStore store = new EveSecureSessionStore(keyProvider);
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeA, new EveSecureSessionStore.SessionRecord("tokA", "tg:42009", exp)));
        assertTrue(store.writeAndCleanLegacy(
                prefs, scopeB, new EveSecureSessionStore.SessionRecord("tokB", "tg:42010", exp)));
        prefs.edit().putLong(EveSecureSessionStore.pendingLogoutKey(scopeA), System.currentTimeMillis()).commit();

        EveSecureSessionStore restarted = new EveSecureSessionStore(keyProvider);
        assertNull(restarted.readAndMigrate(prefs, scopeA, "tg:42009", System.currentTimeMillis(), 0L));
        EveSecureSessionStore.SessionRecord recB =
                restarted.readAndMigrate(prefs, scopeB, "tg:42010", System.currentTimeMillis(), 0L);
        assertNotNull(recB);
        assertEquals("tokB", recB.token);
    }
}
