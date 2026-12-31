package org.telegram.ui.eve.auth;

import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Android Keystore-backed authenticated storage for persisted student JWT session records.
 *
 * Security properties:
 *  - Uses platform {@code AndroidKeyStore} AES-256-GCM keys exclusively (minimum API 23).
 *  - Preserves the existing shared alias ({@code eve_student_session_aes256_gcm_v3}) for full
 *    compatibility with existing valid {@code v3:} ciphertext and to avoid alias proliferation.
 *  - Never requires StrongBox or biometric prompts so budget devices and silent session
 *    recovery continue working across Android API 23+.
 *  - Never stores cryptographic keys alongside ciphertext and never falls back to writing
 *    new plaintext {@code student_jwt_v2_*} values when Keystore is unavailable.
 *  - Binds ciphertext with GCM Additional Authenticated Data ({@code scope|uid}) so copying
 *    an encrypted record across accounts or scopes fails closed.
 *  - Per-scope monotonic versioning and commit locking serialize writes, migrations, cleanups,
 *    and logouts so stale operations cannot resurrect or overwrite newer sessions.
 *  - Ambiguous Keystore errors ({@link InvalidKeyException}, {@link UnrecoverableKeyException},
 *    provider/service failures) fail closed WITHOUT deleting the shared alias or valid ciphertext.
 *    Only confirmed {@link KeyPermanentlyInvalidatedException} authorizes alias removal.
 *  - Requires strictly positive finite future expiration timestamps for usability and migration.
 *  - Migrates valid legacy {@code v2} records in two durable commits (write v3, then remove v2)
 *    so interrupted migration never loses a valid session.
 *  - Never logs tokens, UIDs, scopes, ciphertext, or key material.
 */
final class EveSecureSessionStore {

    static final String KEY_ENC_JWT_PREFIX = "student_jwt_enc_v3_";
    static final String KEY_PENDING_LOGOUT_PREFIX = "pending_logout_v1_";
    static final String LEGACY_V2_JWT_PREFIX = "student_jwt_v2_";
    static final String LEGACY_V2_EXP_PREFIX = "student_jwt_exp_v2_";
    static final String LEGACY_V2_UID_PREFIX = "student_jwt_uid_v2_";
    static final String LEGACY_V1_JWT_PREFIX = "student_jwt_v1_";
    static final String LEGACY_V1_EXP_PREFIX = "student_jwt_exp_v1_";
    static final String LEGACY_V1_UID_PREFIX = "student_jwt_uid_v1_";

    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "eve_student_session_aes256_gcm_v3";
    private static final String CIPHER_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String PAYLOAD_PREFIX = "v3:";
    private static final int PAYLOAD_VERSION = 3;
    private static final int GCM_TAG_BITS = 128;
    private static final int MAX_IV_BYTES = 32;
    private static final int MIN_IV_BYTES = 12;
    private static final long KEYSTORE_UNAVAILABLE_BACKOFF_MS = 5_000L;

    static final class SessionRecord {
        final String token;
        final String uid;
        final long expiresAtMs;

        SessionRecord(String token, String uid, long expiresAtMs) {
            this.token = token != null ? token : "";
            this.uid = uid != null ? uid : "";
            this.expiresAtMs = expiresAtMs;
        }

        static boolean isValidExpiration(long expiresAtMs, long nowMs, long marginMs) {
            if (expiresAtMs <= 0L) {
                return false;
            }
            long safeMargin = Math.max(0L, marginMs);
            if (expiresAtMs <= safeMargin) {
                return false;
            }
            return nowMs < (expiresAtMs - safeMargin);
        }

        boolean isUsable(long nowMs, long marginMs) {
            return !token.isEmpty() && !uid.isEmpty() && isValidExpiration(expiresAtMs, nowMs, marginMs);
        }

        boolean matchesOwner(@NonNull String expectedUid) {
            return !expectedUid.isEmpty() && expectedUid.equals(uid);
        }
    }

    enum KeyLookupStatus {
        FOUND,
        MISSING,
        INVALIDATED,
        UNAVAILABLE
    }

    enum PersistResult {
        PERSISTED,
        REJECTED_STALE,
        FAILED_INVALID,
        FAILED_KEYSTORE,
        FAILED_STORAGE
    }

    enum CleanupStatus {
        /** Outgoing session keys were durably removed (or confirmed absent after a newer cleanup). */
        COMPLETED_DURABLE,
        /** Cleanup is not durably complete yet (for example, superseded by a newer pending logout). */
        PENDING_CLEANUP,
        /** Cleanup commit failed; scope stays fenced and best-effort pending_logout_v1_ marker was written. */
        FAILED,
        /** Superseded by a genuinely newer durable login/save on this scope; newer session was preserved. */
        SUPERSEDED_BY_LOGIN
    }

    enum ReadStatus {
        FOUND,
        NOT_FOUND,
        WITHIN_MARGIN,
        KEY_UNAVAILABLE,
        INVALID
    }

    static final class WriteOutcome {
        final PersistResult result;
        final long scopeVersion;

        WriteOutcome(@NonNull PersistResult result, long scopeVersion) {
            this.result = result;
            this.scopeVersion = scopeVersion;
        }
    }

    static final class ReadOutcome {
        final ReadStatus status;
        @Nullable
        final SessionRecord record;
        final long scopeVersion;
        final boolean migrationPending;

        ReadOutcome(@NonNull ReadStatus status, @Nullable SessionRecord record, long scopeVersion) {
            this(status, record, scopeVersion, false);
        }

        ReadOutcome(
                @NonNull ReadStatus status,
                @Nullable SessionRecord record,
                long scopeVersion,
                boolean migrationPending) {
            this.status = status;
            this.record = record;
            this.scopeVersion = scopeVersion;
            this.migrationPending = migrationPending;
        }
    }

    static final class KeyLookupResult {
        final KeyLookupStatus status;
        @Nullable
        final SecretKey key;

        private KeyLookupResult(@NonNull KeyLookupStatus status, @Nullable SecretKey key) {
            this.status = status;
            this.key = key;
        }

        static KeyLookupResult found(@NonNull SecretKey key) {
            return new KeyLookupResult(KeyLookupStatus.FOUND, key);
        }

        static KeyLookupResult missing() {
            return new KeyLookupResult(KeyLookupStatus.MISSING, null);
        }

        static KeyLookupResult invalidated() {
            return new KeyLookupResult(KeyLookupStatus.INVALIDATED, null);
        }

        static KeyLookupResult unavailable() {
            return new KeyLookupResult(KeyLookupStatus.UNAVAILABLE, null);
        }
    }

    interface KeyProvider {
        @Nullable
        SecretKey getOrCreateKey();

        @NonNull
        KeyLookupResult lookupExistingKey();

        /**
         * Drops only an in-memory cached key handle so the next lookup reloads from Keystore.
         * Must NEVER delete the underlying Keystore alias.
         */
        default void refreshKeyHandle() {
        }

        /**
         * Deletes the underlying Keystore alias strictly after confirmed permanent invalidation
         * ({@link KeyPermanentlyInvalidatedException}).
         */
        void invalidateKey();
    }

    interface CipherProvider {
        @NonNull
        Cipher getCipher(@NonNull String transformation) throws GeneralSecurityException;
    }

    interface WriteGuard {
        boolean canPersist();
    }

    interface PersistHook {
        boolean commitEncrypted(@NonNull SharedPreferences prefs, @NonNull String key, @NonNull String value);

        /**
         * Atomically persists the encrypted record and removes obsolete keys (such as
         * {@code pending_logout_v1_} and legacy v1/v2 entries) in one {@link SharedPreferences.Editor#commit()}.
         * Legacy custom implementations overriding only {@link #commitEncrypted} fail closed if
         * follow-up removal of present obsolete keys does not commit.
         */
        default boolean commitEncryptedAndRemove(
                @NonNull SharedPreferences prefs,
                @NonNull String key,
                @NonNull String value,
                @Nullable String[] keysToRemove) {
            if (!commitEncrypted(prefs, key, value)) {
                return false;
            }
            if (keysToRemove == null || keysToRemove.length == 0) {
                return true;
            }
            SharedPreferences.Editor editor = null;
            for (String removeKey : keysToRemove) {
                if (removeKey != null && !removeKey.isEmpty() && prefs.contains(removeKey)) {
                    if (editor == null) {
                        editor = prefs.edit();
                    }
                    editor.remove(removeKey);
                }
            }
            return editor == null || editor.commit();
        }
    }

    interface RemoveHook {
        boolean removeScope(@NonNull SharedPreferences prefs, @NonNull String scope, @Nullable String[] extraKeysToRemove);
    }

    /**
     * Per-scope lifecycle state. {@code commitLock} is ONLY held across fast guard checks and
     * SharedPreferences mutations — never across Keystore, Cipher, network, or UI callbacks.
     * {@code version} is incremented atomically on every mutation or invalidation.
     */
    private static final class ScopeState {
        final Object commitLock = new Object();
        final AtomicLong version = new AtomicLong(0L);
        final AtomicLong writeEpoch = new AtomicLong(0L);
        volatile long lastInvalidatedVersion = -1L;
        volatile long pendingCleanupVersion = -1L;
        volatile long lastDurableWriteVersion = -1L;
        volatile long lastCompletedCleanupVersion = -1L;
    }

    private static final class AndroidKeyStoreKeyProvider implements KeyProvider {
        private final Object keyLock = new Object();
        @Nullable
        private volatile SecretKey cachedKey;
        private volatile long unavailableUntilElapsedMs = 0L;

        private boolean isInBackoff() {
            long until = unavailableUntilElapsedMs;
            return until > 0L && SystemClock.elapsedRealtime() < until;
        }

        private void recordTransientFailure() {
            unavailableUntilElapsedMs = SystemClock.elapsedRealtime() + KEYSTORE_UNAVAILABLE_BACKOFF_MS;
        }

        private void clearBackoff() {
            unavailableUntilElapsedMs = 0L;
        }

        @Override
        @Nullable
        public SecretKey getOrCreateKey() {
            KeyLookupResult existing = lookupExistingKey();
            if (existing.status == KeyLookupStatus.FOUND && existing.key != null) {
                return existing.key;
            }
            // Never destroy or recreate the shared alias on transient/ambiguous errors.
            if (existing.status == KeyLookupStatus.UNAVAILABLE) {
                return null;
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || isInBackoff()) {
                return null;
            }
            synchronized (keyLock) {
                if (cachedKey != null) {
                    return cachedKey;
                }
                if (isInBackoff()) {
                    return null;
                }
                try {
                    KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
                    ks.load(null);
                    if (ks.containsAlias(KEY_ALIAS)) {
                        try {
                            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
                            if (entry instanceof KeyStore.SecretKeyEntry) {
                                SecretKey loaded = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                                if (loaded != null) {
                                    cachedKey = loaded;
                                    clearBackoff();
                                    return loaded;
                                }
                            }
                            // Unexpected entry state without confirmed permanent invalidation:
                            // fail closed without deleting the shared alias.
                            recordTransientFailure();
                            return null;
                        } catch (Throwable entryErr) {
                            if (isPermanentlyInvalidatedError(entryErr)) {
                                // Only confirmed KeyPermanentlyInvalidatedException may remove the alias.
                                try {
                                    ks.deleteEntry(KEY_ALIAS);
                                } catch (Throwable cleanupErr) {
                                    recordTransientFailure();
                                    FileLog.e("EveSecureSessionStore: invalidated alias removal failed", cleanupErr);
                                    return null;
                                }
                            } else {
                                recordTransientFailure();
                                FileLog.e("EveSecureSessionStore: keystore key lookup unavailable", entryErr);
                                return null;
                            }
                        }
                    }
                    KeyGenerator keyGenerator = KeyGenerator.getInstance(
                            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
                    KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .setRandomizedEncryptionRequired(true)
                            .build();
                    keyGenerator.init(spec);
                    SecretKey generated = keyGenerator.generateKey();
                    cachedKey = generated;
                    clearBackoff();
                    return generated;
                } catch (Throwable t) {
                    recordTransientFailure();
                    FileLog.e("EveSecureSessionStore: keystore key creation unavailable", t);
                    return null;
                }
            }
        }

        @Override
        @NonNull
        public KeyLookupResult lookupExistingKey() {
            SecretKey mem = cachedKey;
            if (mem != null) {
                return KeyLookupResult.found(mem);
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || isInBackoff()) {
                return KeyLookupResult.unavailable();
            }
            synchronized (keyLock) {
                if (cachedKey != null) {
                    return KeyLookupResult.found(cachedKey);
                }
                if (isInBackoff()) {
                    return KeyLookupResult.unavailable();
                }
                try {
                    KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
                    ks.load(null);
                    if (!ks.containsAlias(KEY_ALIAS)) {
                        clearBackoff();
                        return KeyLookupResult.missing();
                    }
                    KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
                    if (entry instanceof KeyStore.SecretKeyEntry) {
                        SecretKey loaded = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                        if (loaded != null) {
                            cachedKey = loaded;
                            clearBackoff();
                            return KeyLookupResult.found(loaded);
                        }
                    }
                    // Ambiguous entry type or null key: do NOT classify as permanent loss.
                    recordTransientFailure();
                    return KeyLookupResult.unavailable();
                } catch (Throwable t) {
                    if (isPermanentlyInvalidatedError(t)) {
                        FileLog.e("EveSecureSessionStore: keystore key permanently invalidated", t);
                        return KeyLookupResult.invalidated();
                    }
                    recordTransientFailure();
                    FileLog.e("EveSecureSessionStore: keystore key lookup unavailable", t);
                    return KeyLookupResult.unavailable();
                }
            }
        }

        @Override
        public void refreshKeyHandle() {
            synchronized (keyLock) {
                cachedKey = null;
            }
        }

        @Override
        public void invalidateKey() {
            synchronized (keyLock) {
                cachedKey = null;
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                    return;
                }
                try {
                    KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
                    ks.load(null);
                    if (ks.containsAlias(KEY_ALIAS)) {
                        ks.deleteEntry(KEY_ALIAS);
                    }
                } catch (Throwable t) {
                    recordTransientFailure();
                    FileLog.e("EveSecureSessionStore: keystore alias cleanup failed", t);
                }
            }
        }
    }

    private static final PersistHook DEFAULT_PERSIST_HOOK = new PersistHook() {
        @Override
        public boolean commitEncrypted(@NonNull SharedPreferences prefs, @NonNull String key, @NonNull String value) {
            return prefs.edit().putString(key, value).commit();
        }

        @Override
        public boolean commitEncryptedAndRemove(
                @NonNull SharedPreferences prefs,
                @NonNull String key,
                @NonNull String value,
                @Nullable String[] keysToRemove) {
            SharedPreferences.Editor editor = prefs.edit().putString(key, value);
            if (keysToRemove != null) {
                for (String removeKey : keysToRemove) {
                    if (removeKey != null && !removeKey.isEmpty()) {
                        editor.remove(removeKey);
                    }
                }
            }
            return editor.commit();
        }
    };

    private static final RemoveHook DEFAULT_REMOVE_HOOK = (prefs, scope, extraKeysToRemove) -> {
        SharedPreferences.Editor editor = prefs.edit();
        clearScope(editor, scope);
        if (extraKeysToRemove != null) {
            for (String extra : extraKeysToRemove) {
                if (extra != null && !extra.isEmpty()) {
                    editor.remove(extra);
                }
            }
        }
        return editor.commit();
    };

    private static final CipherProvider DEFAULT_CIPHER_PROVIDER = Cipher::getInstance;

    private final KeyProvider keyProvider;
    private final PersistHook persistHook;
    private final CipherProvider cipherProvider;
    private final RemoveHook removeHook;
    private final Object cryptoLock = new Object();
    private final ConcurrentHashMap<String, ScopeState> scopeStates = new ConcurrentHashMap<>();

    EveSecureSessionStore() {
        this(new AndroidKeyStoreKeyProvider(), DEFAULT_PERSIST_HOOK, DEFAULT_CIPHER_PROVIDER, DEFAULT_REMOVE_HOOK);
    }

    EveSecureSessionStore(@NonNull KeyProvider keyProvider) {
        this(keyProvider, DEFAULT_PERSIST_HOOK, DEFAULT_CIPHER_PROVIDER, DEFAULT_REMOVE_HOOK);
    }

    EveSecureSessionStore(@NonNull KeyProvider keyProvider, @NonNull PersistHook persistHook) {
        this(keyProvider, persistHook, DEFAULT_CIPHER_PROVIDER, DEFAULT_REMOVE_HOOK);
    }

    EveSecureSessionStore(
            @NonNull KeyProvider keyProvider,
            @NonNull PersistHook persistHook,
            @NonNull CipherProvider cipherProvider) {
        this(keyProvider, persistHook, cipherProvider, DEFAULT_REMOVE_HOOK);
    }

    EveSecureSessionStore(
            @NonNull KeyProvider keyProvider,
            @NonNull PersistHook persistHook,
            @NonNull CipherProvider cipherProvider,
            @NonNull RemoveHook removeHook) {
        this.keyProvider = keyProvider;
        this.persistHook = persistHook;
        this.cipherProvider = cipherProvider;
        this.removeHook = removeHook;
    }

    @NonNull
    private ScopeState stateFor(@NonNull String cleanScope) {
        return scopeStates.computeIfAbsent(cleanScope, k -> new ScopeState());
    }

    long currentScopeVersion(@NonNull String scope) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return 0L;
        }
        return stateFor(cleanScope).version.get();
    }

    long currentWriteEpoch(@NonNull String scope) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return 0L;
        }
        return stateFor(cleanScope).writeEpoch.get();
    }

    long currentInvalidationVersion(@NonNull String scope) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return -1L;
        }
        return stateFor(cleanScope).lastInvalidatedVersion;
    }

    boolean isVersionStillValid(@NonNull String scope, long version) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty() || version < 0L) {
            return false;
        }
        // Operations captured BEFORE invalidation have version < lastInvalidatedVersion.
        // Operations starting AT or AFTER invalidation have version >= lastInvalidatedVersion.
        return version >= stateFor(cleanScope).lastInvalidatedVersion;
    }

    /**
     * Advances a scope's monotonic version and writeEpoch for an in-memory-only session write
     * when neither an invalidation nor an intervening explicit write superseded this operation.
     * Returns {@code -1L} if superseded concurrently.
     */
    long nextMemoryVersionIfUnchanged(
            @NonNull String scope,
            long expectedInvalidationVersion,
            long expectedWriteEpoch) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return -1L;
        }
        ScopeState state = stateFor(cleanScope);
        synchronized (state.commitLock) {
            if (state.lastInvalidatedVersion != expectedInvalidationVersion
                    || state.writeEpoch.get() != expectedWriteEpoch) {
                return -1L;
            }
            state.writeEpoch.incrementAndGet();
            return state.version.incrementAndGet();
        }
    }

    @NonNull
    Map<String, Long> snapshotScopeVersions() {
        Map<String, Long> snapshot = new HashMap<>();
        for (Map.Entry<String, ScopeState> entry : scopeStates.entrySet()) {
            snapshot.put(entry.getKey(), entry.getValue().version.get());
        }
        return snapshot;
    }

    /**
     * Atomically clears all preferences only if no tracked scope changed version since
     * {@code expectedVersions} was captured. Acquires per-scope locks in sorted order
     * to prevent deadlocks while eliminating check-to-commit races.
     */
    boolean clearAllIfUnchanged(
            @NonNull SharedPreferences prefs,
            @NonNull Map<String, Long> expectedVersions) {
        List<String> keys = new ArrayList<>(scopeStates.keySet());
        for (String expectedKey : expectedVersions.keySet()) {
            if (!scopeStates.containsKey(expectedKey)) {
                keys.add(expectedKey);
            }
        }
        Collections.sort(keys);
        List<ScopeState> locked = new ArrayList<>(keys.size());
        for (String key : keys) {
            locked.add(stateFor(key));
        }
        return clearAllLockedRecursive(prefs, keys, locked, expectedVersions, 0);
    }

    private static boolean clearAllLockedRecursive(
            @NonNull SharedPreferences prefs,
            @NonNull List<String> keys,
            @NonNull List<ScopeState> states,
            @NonNull Map<String, Long> expectedVersions,
            int index) {
        if (index == states.size()) {
            for (int i = 0; i < keys.size(); i++) {
                Long expected = expectedVersions.get(keys.get(i));
                long actual = states.get(i).version.get();
                if (expected == null) {
                    if (actual != 0L) {
                        return false;
                    }
                } else if (actual != expected.longValue()) {
                    return false;
                }
            }
            boolean committed = prefs.edit().clear().commit();
            if (committed) {
                for (int i = 0; i < keys.size(); i++) {
                    ScopeState st = states.get(i);
                    long clearedAt = st.version.get();
                    st.lastCompletedCleanupVersion = Math.max(st.lastCompletedCleanupVersion, clearedAt);
                    if (st.pendingCleanupVersion <= clearedAt) {
                        st.pendingCleanupVersion = -1L;
                    }
                }
            } else {
                for (int i = 0; i < keys.size(); i++) {
                    writePendingLogoutMarkerBestEffort(prefs, keys.get(i));
                }
            }
            return committed;
        }
        synchronized (states.get(index).commitLock) {
            return clearAllLockedRecursive(prefs, keys, states, expectedVersions, index + 1);
        }
    }

    /**
     * Lock-free invalidation for immediate logout/account-switch fencing.
     * Any in-flight write, migration, or read that started at an earlier version will abort
     * before publishing to memory or committing to disk.
     *
     * @return the new monotonic version for this scope, suitable for {@link #clearScopeIfVersionMatches}.
     */
    long invalidateScope(@NonNull String scope) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return 0L;
        }
        ScopeState state = stateFor(cleanScope);
        long next = state.version.incrementAndGet();
        state.writeEpoch.incrementAndGet();
        state.lastInvalidatedVersion = next;
        return next;
    }

    /**
     * Lock-free logout fencing that also blocks any subsequent reads or legacy v2->v3 migrations
     * of the outgoing disk record until either cleanup commits or a fresh durable login replaces it.
     */
    long beginLogoutCleanup(@NonNull String scope) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return 0L;
        }
        ScopeState state = stateFor(cleanScope);
        long next = state.version.incrementAndGet();
        state.writeEpoch.incrementAndGet();
        state.lastInvalidatedVersion = next;
        state.pendingCleanupVersion = next;
        return next;
    }

    /**
     * Invalidates all currently tracked scopes without blocking and fences reads/migrations
     * until full cleanup completes (used strictly for destructive full-store wipe).
     */
    void invalidateAllScopes() {
        for (ScopeState state : scopeStates.values()) {
            long next = state.version.incrementAndGet();
            state.writeEpoch.incrementAndGet();
            state.lastInvalidatedVersion = next;
            state.pendingCleanupVersion = next;
        }
    }

    @NonNull
    static String encKey(@NonNull String scope) {
        return KEY_ENC_JWT_PREFIX + scope;
    }

    @NonNull
    private static byte[] buildAad(@NonNull String scope, @NonNull String uid) {
        return ("eve_student_jwt_v3|" + scope + "|" + uid).getBytes(StandardCharsets.UTF_8);
    }

    @NonNull
    static String pendingLogoutKey(@NonNull String scope) {
        return KEY_PENDING_LOGOUT_PREFIX + scope;
    }

    static boolean hasPendingLogoutMarker(@NonNull SharedPreferences prefs, @NonNull String scope) {
        return prefs.contains(pendingLogoutKey(scope));
    }

    private static void writePendingLogoutMarkerBestEffort(@NonNull SharedPreferences prefs, @NonNull String scope) {
        try {
            prefs.edit().putLong(pendingLogoutKey(scope), System.currentTimeMillis()).commit();
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasAnyPersistedSessionArtifact(@NonNull SharedPreferences prefs, @NonNull String scope) {
        return hasPendingLogoutMarker(prefs, scope)
                || prefs.contains(encKey(scope))
                || prefs.contains(LEGACY_V2_JWT_PREFIX + scope)
                || prefs.contains(LEGACY_V2_EXP_PREFIX + scope)
                || prefs.contains(LEGACY_V2_UID_PREFIX + scope)
                || prefs.contains(LEGACY_V1_JWT_PREFIX + scope)
                || prefs.contains(LEGACY_V1_EXP_PREFIX + scope)
                || prefs.contains(LEGACY_V1_UID_PREFIX + scope);
    }

    /**
     * Keys retired atomically alongside a fresh encrypted {@code v3} commit.
     * Legacy {@code v2} entries are intentionally excluded here and removed in Step 2 via
     * {@link #removeLegacyV2IfPresent} only after post-commit guard checks accept the write,
     * preserving a valid legacy {@code v2} session if a non-invalidating stale write rolls back
     * (without ever rewriting plaintext credentials to disk).
     */
    @NonNull
    private static String[] freshWriteRemovalKeys(@NonNull String scope) {
        return new String[] {
                pendingLogoutKey(scope),
                LEGACY_V1_JWT_PREFIX + scope,
                LEGACY_V1_EXP_PREFIX + scope,
                LEGACY_V1_UID_PREFIX + scope
        };
    }

    @NonNull
    private static String[] legacyV1RemovalKeys(@NonNull String scope) {
        return new String[] {
                LEGACY_V1_JWT_PREFIX + scope,
                LEGACY_V1_EXP_PREFIX + scope,
                LEGACY_V1_UID_PREFIX + scope
        };
    }

    static void clearScope(@NonNull SharedPreferences.Editor editor, @NonNull String scope) {
        editor.remove(encKey(scope))
                .remove(pendingLogoutKey(scope))
                .remove(LEGACY_V2_JWT_PREFIX + scope)
                .remove(LEGACY_V2_EXP_PREFIX + scope)
                .remove(LEGACY_V2_UID_PREFIX + scope)
                .remove(LEGACY_V1_JWT_PREFIX + scope)
                .remove(LEGACY_V1_EXP_PREFIX + scope)
                .remove(LEGACY_V1_UID_PREFIX + scope);
    }

    /**
     * Boolean wrapper over {@link #clearScopeIfVersionMatchesStatus}.
     * Returns {@code true} strictly when outgoing keys were durably removed
     * ({@link CleanupStatus#COMPLETED_DURABLE}) or replaced by a genuinely newer durable login
     * ({@link CleanupStatus#SUPERSEDED_BY_LOGIN}). Returns {@code false} for
     * {@link CleanupStatus#PENDING_CLEANUP} and {@link CleanupStatus#FAILED} so a superseded
     * overlapping logout never falsely certifies durability while the outgoing token remains readable.
     */
    boolean clearScopeIfVersionMatches(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            long expectedVersion,
            @Nullable String... extraKeysToRemove) {
        CleanupStatus status = clearScopeIfVersionMatchesStatus(prefs, scope, expectedVersion, extraKeysToRemove);
        return status == CleanupStatus.COMPLETED_DURABLE || status == CleanupStatus.SUPERSEDED_BY_LOGIN;
    }

    /**
     * Removes persisted session keys (and optional extra keys) only if this cleanup still owns
     * removal for {@code scope}, returning an explicit {@link CleanupStatus}:
     * <ul>
     *   <li>{@link CleanupStatus#COMPLETED_DURABLE}: outgoing keys were durably removed (or confirmed
     *       absent after a newer completed cleanup with no newer durable login).</li>
     *   <li>{@link CleanupStatus#PENDING_CLEANUP}: a newer logout cleanup is still pending (or disk
     *       state is not yet confirmed clean); this caller must NOT certify durability.</li>
     *   <li>{@link CleanupStatus#FAILED}: removal commit failed; scope stays fenced in memory and
     *       a best-effort {@code pending_logout_v1_} marker was written.</li>
     *   <li>{@link CleanupStatus#SUPERSEDED_BY_LOGIN}: a genuinely newer durable login replaced the
     *       outgoing session; the fresh session is preserved untouched.</li>
     * </ul>
     */
    @NonNull
    CleanupStatus clearScopeIfVersionMatchesStatus(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            long expectedVersion,
            @Nullable String... extraKeysToRemove) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return CleanupStatus.FAILED;
        }
        ScopeState state = stateFor(cleanScope);
        synchronized (state.commitLock) {
            if (state.lastDurableWriteVersion > expectedVersion) {
                return CleanupStatus.SUPERSEDED_BY_LOGIN;
            }
            boolean exactVersionMatch = state.version.get() == expectedVersion;
            boolean pendingCleanupOnly = !exactVersionMatch && state.pendingCleanupVersion == expectedVersion;
            if (exactVersionMatch || pendingCleanupOnly) {
                boolean committed;
                try {
                    committed = removeHook.removeScope(prefs, cleanScope, exactVersionMatch ? extraKeysToRemove : null);
                } catch (Throwable t) {
                    FileLog.e("EveSecureSessionStore: scoped session cleanup failed", t);
                    committed = false;
                }
                if (committed) {
                    state.lastCompletedCleanupVersion = Math.max(state.lastCompletedCleanupVersion, expectedVersion);
                    if (state.pendingCleanupVersion == expectedVersion) {
                        state.pendingCleanupVersion = -1L;
                    }
                    if (state.lastDurableWriteVersion > expectedVersion) {
                        return CleanupStatus.SUPERSEDED_BY_LOGIN;
                    }
                    if (state.pendingCleanupVersion > expectedVersion) {
                        return CleanupStatus.PENDING_CLEANUP;
                    }
                    return CleanupStatus.COMPLETED_DURABLE;
                }
                writePendingLogoutMarkerBestEffort(prefs, cleanScope);
                return CleanupStatus.FAILED;
            }
            if (state.pendingCleanupVersion > expectedVersion) {
                return CleanupStatus.PENDING_CLEANUP;
            }
            if (state.lastCompletedCleanupVersion > expectedVersion
                    && state.pendingCleanupVersion < 0L
                    && !hasAnyPersistedSessionArtifact(prefs, cleanScope)) {
                return CleanupStatus.COMPLETED_DURABLE;
            }
            return CleanupStatus.PENDING_CLEANUP;
        }
    }

    /**
     * Synchronously invalidates and clears all persisted session keys for {@code scope}.
     * Intended strictly for background callers (such as confirmed account deletion cleanup).
     */
    boolean clearScopeSync(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @Nullable String... extraKeysToRemove) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty()) {
            return false;
        }
        ScopeState state = stateFor(cleanScope);
        synchronized (state.commitLock) {
            long next = state.version.incrementAndGet();
            state.writeEpoch.incrementAndGet();
            state.lastInvalidatedVersion = next;
            state.pendingCleanupVersion = next;
            boolean committed;
            try {
                committed = removeHook.removeScope(prefs, cleanScope, extraKeysToRemove);
            } catch (Throwable t) {
                FileLog.e("EveSecureSessionStore: synchronous scoped session cleanup failed", t);
                committed = false;
            }
            if (committed) {
                state.lastCompletedCleanupVersion = Math.max(state.lastCompletedCleanupVersion, next);
                if (state.pendingCleanupVersion == next) {
                    state.pendingCleanupVersion = -1L;
                }
                return true;
            }
            writePendingLogoutMarkerBestEffort(prefs, cleanScope);
            return false;
        }
    }

    private static void removeLegacyV1IfPresent(@NonNull SharedPreferences prefs, @NonNull String scope) {
        if (prefs.contains(LEGACY_V1_JWT_PREFIX + scope)
                || prefs.contains(LEGACY_V1_EXP_PREFIX + scope)
                || prefs.contains(LEGACY_V1_UID_PREFIX + scope)) {
            prefs.edit()
                    .remove(LEGACY_V1_JWT_PREFIX + scope)
                    .remove(LEGACY_V1_EXP_PREFIX + scope)
                    .remove(LEGACY_V1_UID_PREFIX + scope)
                    .commit();
        }
    }

    private static void removeLegacyV2IfPresent(@NonNull SharedPreferences prefs, @NonNull String scope) {
        if (prefs.contains(LEGACY_V2_JWT_PREFIX + scope)
                || prefs.contains(LEGACY_V2_EXP_PREFIX + scope)
                || prefs.contains(LEGACY_V2_UID_PREFIX + scope)) {
            prefs.edit()
                    .remove(LEGACY_V2_JWT_PREFIX + scope)
                    .remove(LEGACY_V2_EXP_PREFIX + scope)
                    .remove(LEGACY_V2_UID_PREFIX + scope)
                    .commit();
        }
    }

    private static boolean isScopeOwnerMismatch(@NonNull String scope, @NonNull String expectedUid) {
        if (scope.startsWith("tg_")) {
            return !expectedUid.equals("tg:" + scope.substring(3));
        }
        return scope.startsWith("slot_");
    }

    private static boolean matchesLegacyV2OnDisk(
            @NonNull SharedPreferences prefs,
            @NonNull String cleanScope,
            @NonNull String expectedRawToken,
            @NonNull String expectedUid,
            long expectedExp) {
        if (!prefs.contains(LEGACY_V2_EXP_PREFIX + cleanScope)) {
            return false;
        }
        try {
            String curToken = prefs.getString(LEGACY_V2_JWT_PREFIX + cleanScope, null);
            String curUid = prefs.getString(LEGACY_V2_UID_PREFIX + cleanScope, null);
            long curExp = prefs.getLong(LEGACY_V2_EXP_PREFIX + cleanScope, 0L);
            return expectedRawToken.equals(curToken)
                    && expectedUid.equals(curUid != null ? curUid.trim() : "")
                    && expectedExp == curExp;
        } catch (ClassCastException badType) {
            return false;
        }
    }

    /**
     * Encrypts and persists a student session record without ever writing plaintext fallback keys.
     * Cleans up any superseded legacy plaintext entries for the same scope after v3 commits.
     */
    boolean writeAndCleanLegacy(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull SessionRecord record) {
        return writeAndCleanLegacyDetailed(prefs, scope, record, -1L, null) == PersistResult.PERSISTED;
    }

    boolean writeAndCleanLegacy(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull SessionRecord record,
            @Nullable WriteGuard writeGuard) {
        return writeAndCleanLegacyDetailed(prefs, scope, record, -1L, writeGuard) == PersistResult.PERSISTED;
    }

    @NonNull
    PersistResult writeAndCleanLegacyDetailed(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull SessionRecord record,
            long expectedVersion,
            @Nullable WriteGuard writeGuard) {
        return writeAndCleanLegacyOutcome(prefs, scope, record, expectedVersion, writeGuard).result;
    }

    @NonNull
    WriteOutcome writeAndCleanLegacyOutcome(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull SessionRecord record,
            long expectedVersion,
            @Nullable WriteGuard writeGuard) {
        return writeAndCleanLegacyOutcome(prefs, scope, record, expectedVersion, -1L, writeGuard);
    }

    @NonNull
    WriteOutcome writeAndCleanLegacyOutcome(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull SessionRecord record,
            long expectedVersion,
            long expectedWriteEpoch,
            @Nullable WriteGuard writeGuard) {
        String cleanScope = scope.trim();
        if (cleanScope.isEmpty() || record.token.isEmpty() || record.uid.isEmpty() || record.expiresAtMs <= 0L) {
            return new WriteOutcome(PersistResult.FAILED_INVALID, -1L);
        }
        ScopeState state = stateFor(cleanScope);
        final boolean strictVersionPin = expectedVersion >= 0L;
        final long startVersion = strictVersionPin ? expectedVersion : state.version.get();
        final long startWriteEpoch = expectedWriteEpoch >= 0L ? expectedWriteEpoch : state.writeEpoch.get();
        final long startInvalidation = state.lastInvalidatedVersion;
        if (!isWriteStillAllowed(state, strictVersionPin, startVersion, startWriteEpoch, startInvalidation, writeGuard)) {
            return new WriteOutcome(PersistResult.REJECTED_STALE, -1L);
        }
        String encrypted = encrypt(cleanScope, record);
        if (encrypted == null) {
            return new WriteOutcome(PersistResult.FAILED_KEYSTORE, startVersion);
        }
        if (!isWriteStillAllowed(state, strictVersionPin, startVersion, startWriteEpoch, startInvalidation, writeGuard)) {
            return new WriteOutcome(PersistResult.REJECTED_STALE, -1L);
        }
        synchronized (state.commitLock) {
            // Atomic check-and-commit under per-scope lock so logout, switch, or newer explicit
            // write cannot interleave between the guard check and SharedPreferences commit.
            // Format-only v2->v3 migrations advance version (not writeEpoch), so a fresh save
            // overlapping a migration commit proceeds and supersedes the migrated record.
            if (!isWriteStillAllowed(state, strictVersionPin, startVersion, startWriteEpoch, startInvalidation, writeGuard)) {
                return new WriteOutcome(PersistResult.REJECTED_STALE, -1L);
            }
            String previousEnc = null;
            try {
                previousEnc = prefs.getString(encKey(cleanScope), null);
            } catch (ClassCastException ignored) {
                previousEnc = null;
            }
            Long previousPendingLogout = readPendingLogoutTimestamp(prefs, cleanScope);
            boolean hadPendingLogout = hasPendingLogoutMarker(prefs, cleanScope);
            String[] keysToRemove = freshWriteRemovalKeys(cleanScope);
            boolean committed;
            try {
                committed = persistHook.commitEncryptedAndRemove(
                        prefs, encKey(cleanScope), encrypted, keysToRemove);
            } catch (Throwable t) {
                FileLog.e("EveSecureSessionStore: encrypted session commit failed", t);
                if (persistHook != DEFAULT_PERSIST_HOOK) {
                    rollbackCommittedValueIfStillPresent(
                            prefs, state, cleanScope, encrypted, previousEnc,
                            hadPendingLogout, previousPendingLogout, startInvalidation, false);
                }
                return new WriteOutcome(PersistResult.FAILED_STORAGE, startVersion);
            }
            if (!committed) {
                // Legacy custom PersistHook implementations may have committed encKey before failing
                // follow-up marker/legacy removal; roll back so we never claim durability or strand state.
                if (persistHook != DEFAULT_PERSIST_HOOK) {
                    rollbackCommittedValueIfStillPresent(
                            prefs, state, cleanScope, encrypted, previousEnc,
                            hadPendingLogout, previousPendingLogout, startInvalidation, false);
                }
                return new WriteOutcome(PersistResult.FAILED_STORAGE, startVersion);
            }
            // Defend against a concurrent lock-free invalidation (e.g. UI-thread logout) or
            // account switch occurring while persistHook was suspended mid-commit.
            if (!isWriteStillAllowed(state, strictVersionPin, startVersion, startWriteEpoch, startInvalidation, writeGuard)) {
                rollbackCommittedValueIfStillPresent(
                        prefs, state, cleanScope, encrypted, previousEnc,
                        hadPendingLogout, previousPendingLogout, startInvalidation, true);
                return new WriteOutcome(PersistResult.REJECTED_STALE, -1L);
            }
            long nextVersion = state.version.incrementAndGet();
            state.writeEpoch.incrementAndGet();
            state.lastDurableWriteVersion = nextVersion;
            state.pendingCleanupVersion = -1L;
            // Step 2: retire legacy v2 only after Step 1 and post-commit guards both succeeded.
            // If the process dies before Step 2 finishes, readAndMigrateOutcome decrypts v3 first
            // and finishes removing legacy v2 on cold restart.
            removeLegacyV2IfPresent(prefs, cleanScope);
            return new WriteOutcome(PersistResult.PERSISTED, nextVersion);
        }
    }

    @Nullable
    private static Long readPendingLogoutTimestamp(@NonNull SharedPreferences prefs, @NonNull String scope) {
        String key = pendingLogoutKey(scope);
        if (!prefs.contains(key)) {
            return null;
        }
        try {
            return prefs.getLong(key, System.currentTimeMillis());
        } catch (ClassCastException badType) {
            return System.currentTimeMillis();
        }
    }

    private static boolean isWriteStillAllowed(
            @NonNull ScopeState state,
            boolean strictVersionPin,
            long startVersion,
            long startWriteEpoch,
            long startInvalidation,
            @Nullable WriteGuard writeGuard) {
        if (writeGuard != null && !writeGuard.canPersist()) {
            return false;
        }
        if (state.lastInvalidatedVersion != startInvalidation) {
            return false;
        }
        if (strictVersionPin) {
            return state.version.get() == startVersion;
        }
        return state.writeEpoch.get() == startWriteEpoch;
    }

    private static void rollbackCommittedValueIfStillPresent(
            @NonNull SharedPreferences prefs,
            @NonNull ScopeState state,
            @NonNull String cleanScope,
            @NonNull String committedEncrypted,
            @Nullable String previousEncrypted,
            boolean hadPendingLogout,
            @Nullable Long previousPendingLogout,
            long startInvalidation,
            boolean clearOnInvalidation) {
        try {
            String current = prefs.getString(encKey(cleanScope), null);
            if (committedEncrypted.equals(current)) {
                SharedPreferences.Editor editor = prefs.edit();
                if (clearOnInvalidation && state.lastInvalidatedVersion != startInvalidation) {
                    clearScope(editor, cleanScope);
                    if (hadPendingLogout) {
                        editor.putLong(pendingLogoutKey(cleanScope),
                                previousPendingLogout != null ? previousPendingLogout : System.currentTimeMillis());
                    }
                } else {
                    if (previousEncrypted != null) {
                        editor.putString(encKey(cleanScope), previousEncrypted);
                    } else {
                        editor.remove(encKey(cleanScope));
                    }
                    if (hadPendingLogout && !prefs.contains(pendingLogoutKey(cleanScope))) {
                        editor.putLong(pendingLogoutKey(cleanScope),
                                previousPendingLogout != null ? previousPendingLogout : System.currentTimeMillis());
                    }
                }
                if (!editor.commit() && clearOnInvalidation && state.lastInvalidatedVersion != startInvalidation) {
                    writePendingLogoutMarkerBestEffort(prefs, cleanScope);
                }
            }
        } catch (Throwable t) {
            FileLog.e("EveSecureSessionStore: stale commit rollback failed", t);
        }
    }

    /**
     * Reads and validates the student session record for {@code scope} and {@code expectedUid}.
     * Migrates valid legacy {@code v2} plaintext records to encrypted {@code v3} when Keystore
     * is available, using two-step commit (write v3 first, then remove v2) guarded by the
     * scope's monotonic version and optional {@link WriteGuard}.
     */
    @Nullable
    SessionRecord readAndMigrate(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull String expectedUid,
            long nowMs,
            long marginMs) {
        return readAndMigrate(prefs, scope, expectedUid, nowMs, marginMs, null);
    }

    @Nullable
    SessionRecord readAndMigrate(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull String expectedUid,
            long nowMs,
            long marginMs,
            @Nullable WriteGuard writeGuard) {
        return readAndMigrateOutcome(prefs, scope, expectedUid, nowMs, marginMs, writeGuard).record;
    }

    @NonNull
    ReadOutcome readAndMigrateOutcome(
            @NonNull SharedPreferences prefs,
            @NonNull String scope,
            @NonNull String expectedUid,
            long nowMs,
            long marginMs,
            @Nullable WriteGuard writeGuard) {
        String cleanScope = scope.trim();
        String cleanExpectedUid = expectedUid.trim();
        if (cleanScope.isEmpty() || cleanExpectedUid.isEmpty()) {
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }
        ScopeState state = stateFor(cleanScope);
        long startVersion = state.version.get();
        long startInvalidation = state.lastInvalidatedVersion;

        // Legacy v1 plaintext tokens are permanently retired and never trusted under any identity.
        // Removing them leaves profile metadata, pending submissions, v2, and v3 records untouched.
        synchronized (state.commitLock) {
            if (state.version.get() == startVersion) {
                removeLegacyV1IfPresent(prefs, cleanScope);
            }
        }

        // Fence reads and migrations of an outgoing session while logout cleanup is pending
        // (in memory OR persisted via pending_logout_v1_ across a cold restart after failed cleanup).
        if (state.pendingCleanupVersion >= 0L) {
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }
        if (hasPendingLogoutMarker(prefs, cleanScope)) {
            synchronized (state.commitLock) {
                if (state.version.get() == startVersion && hasPendingLogoutMarker(prefs, cleanScope)) {
                    try {
                        removeHook.removeScope(prefs, cleanScope, null);
                    } catch (Throwable t) {
                        FileLog.e("EveSecureSessionStore: pending logout cleanup retry failed", t);
                    }
                }
            }
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }

        // 1. Prefer encrypted v3 storage when present.
        if (prefs.contains(encKey(cleanScope))) {
            String rawEnc = prefs.getString(encKey(cleanScope), null);
            DecryptOutcome outcome = decrypt(cleanScope, cleanExpectedUid, rawEnc);
            if (outcome.status == DecryptStatus.OK && outcome.record != null) {
                if (state.version.get() != startVersion || (writeGuard != null && !writeGuard.canPersist())) {
                    return new ReadOutcome(ReadStatus.INVALID, null, -1L);
                }
                synchronized (state.commitLock) {
                    if (state.version.get() != startVersion || (writeGuard != null && !writeGuard.canPersist())) {
                        return new ReadOutcome(ReadStatus.INVALID, null, -1L);
                    }
                    // Completes any interrupted migration where v3 was committed before v2 removal.
                    removeLegacyV2IfPresent(prefs, cleanScope);
                    if (!outcome.record.isUsable(nowMs, 0L)) {
                        String current = prefs.getString(encKey(cleanScope), null);
                        if (rawEnc != null && rawEnc.equals(current)) {
                            prefs.edit().remove(encKey(cleanScope)).commit();
                            state.version.incrementAndGet();
                        }
                        return new ReadOutcome(ReadStatus.INVALID, null, -1L);
                    }
                }
                if (state.version.get() != startVersion || (writeGuard != null && !writeGuard.canPersist())) {
                    return new ReadOutcome(ReadStatus.INVALID, null, -1L);
                }
                return outcome.record.isUsable(nowMs, marginMs)
                        ? new ReadOutcome(ReadStatus.FOUND, outcome.record, startVersion)
                        : new ReadOutcome(ReadStatus.WITHIN_MARGIN, null, startVersion);
            }
            if (outcome.status == DecryptStatus.KEY_UNAVAILABLE) {
                // Transient Keystore outage, provider failure, or ambiguous key-handle error:
                // fail closed WITHOUT wiping valid ciphertext or the shared alias.
                return new ReadOutcome(ReadStatus.KEY_UNAVAILABLE, null, startVersion);
            }
            if (outcome.status == DecryptStatus.TAG_MISMATCH
                    && isScopeOwnerMismatch(cleanScope, cleanExpectedUid)) {
                // Mismatched caller UID / shared slot read: fail closed WITHOUT erasing another owner's session.
                return new ReadOutcome(ReadStatus.INVALID, null, -1L);
            }
            // Corrupt, tampered (for the matching scope owner), missing-key, or confirmed
            // permanently invalidated key: remove ONLY this scope's token entries (preserving
            // profile metadata, pending submissions, and other accounts) and never downgrade to v2.
            if (outcome.status == DecryptStatus.KEY_INVALIDATED) {
                keyProvider.invalidateKey();
            }
            synchronized (state.commitLock) {
                if (state.version.get() == startVersion && (writeGuard == null || writeGuard.canPersist())) {
                    String current = prefs.getString(encKey(cleanScope), null);
                    if ((rawEnc == null && current == null && prefs.contains(encKey(cleanScope)))
                            || (rawEnc != null && rawEnc.equals(current))) {
                        SharedPreferences.Editor editor = prefs.edit();
                        clearScope(editor, cleanScope);
                        editor.commit();
                        state.version.incrementAndGet();
                    }
                }
            }
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }

        // 2. One-time safe migration from valid legacy v2 plaintext record.
        String rawLegacyToken;
        String rawLegacyUid;
        boolean hasExpKey;
        long legacyExp = 0L;
        try {
            rawLegacyToken = prefs.getString(LEGACY_V2_JWT_PREFIX + cleanScope, null);
            rawLegacyUid = prefs.getString(LEGACY_V2_UID_PREFIX + cleanScope, null);
            hasExpKey = prefs.contains(LEGACY_V2_EXP_PREFIX + cleanScope);
            if (hasExpKey) {
                legacyExp = prefs.getLong(LEGACY_V2_EXP_PREFIX + cleanScope, 0L);
            }
        } catch (ClassCastException badType) {
            synchronized (state.commitLock) {
                if (state.version.get() == startVersion
                        && !prefs.contains(encKey(cleanScope))
                        && (writeGuard == null || writeGuard.canPersist())) {
                    removeLegacyV2IfPresent(prefs, cleanScope);
                    state.version.incrementAndGet();
                }
            }
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }
        if (rawLegacyToken == null || rawLegacyToken.trim().isEmpty()) {
            return new ReadOutcome(ReadStatus.NOT_FOUND, null, startVersion);
        }
        String cleanStoredUid = rawLegacyUid != null ? rawLegacyUid.trim() : "";
        // Fail closed: never reconstruct a missing/mismatched subject from slot identity.
        if (!cleanExpectedUid.equals(cleanStoredUid)) {
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }
        if (!hasExpKey || !SessionRecord.isValidExpiration(legacyExp, nowMs, 0L)) {
            // Missing, zero, negative, or expired legacy v2 record is cleaned up and NEVER migrated.
            synchronized (state.commitLock) {
                if (state.version.get() == startVersion
                        && !prefs.contains(encKey(cleanScope))
                        && (writeGuard == null || writeGuard.canPersist())) {
                    String curToken = prefs.getString(LEGACY_V2_JWT_PREFIX + cleanScope, null);
                    if (rawLegacyToken.equals(curToken)) {
                        removeLegacyV2IfPresent(prefs, cleanScope);
                        state.version.incrementAndGet();
                    }
                }
            }
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }
        SessionRecord legacyRecord = new SessionRecord(rawLegacyToken.trim(), cleanStoredUid, legacyExp);

        // Encrypt outside commitLock so slow Keystore operations never block other ops on this scope.
        if (state.version.get() != startVersion
                || state.pendingCleanupVersion >= 0L
                || (writeGuard != null && !writeGuard.canPersist())) {
            return new ReadOutcome(ReadStatus.INVALID, null, -1L);
        }
        String encrypted = encrypt(cleanScope, legacyRecord);
        if (encrypted == null) {
            // Keystore temporarily unavailable: leave existing valid v2 intact without forcing logout
            // or writing any new plaintext, unless superseded in the meantime.
            if (state.version.get() != startVersion
                    || state.pendingCleanupVersion >= 0L
                    || (writeGuard != null && !writeGuard.canPersist())) {
                return new ReadOutcome(ReadStatus.INVALID, null, -1L);
            }
            return new ReadOutcome(
                    ReadStatus.KEY_UNAVAILABLE,
                    legacyRecord.isUsable(nowMs, marginMs) ? legacyRecord : null,
                    startVersion,
                    true);
        }

        // Atomic guarded two-step migration commit: write v3 (+ remove legacy v1) FIRST, then remove v2.
        synchronized (state.commitLock) {
            if (state.version.get() != startVersion
                    || state.pendingCleanupVersion >= 0L
                    || hasPendingLogoutMarker(prefs, cleanScope)
                    || (writeGuard != null && !writeGuard.canPersist())
                    || prefs.contains(encKey(cleanScope))
                    || !matchesLegacyV2OnDisk(prefs, cleanScope, rawLegacyToken, cleanStoredUid, legacyExp)) {
                return new ReadOutcome(ReadStatus.INVALID, null, -1L);
            }
            boolean committed;
            try {
                committed = persistHook.commitEncryptedAndRemove(
                        prefs, encKey(cleanScope), encrypted, legacyV1RemovalKeys(cleanScope));
            } catch (Throwable t) {
                FileLog.e("EveSecureSessionStore: migration encrypted commit failed", t);
                committed = false;
            }
            if (committed) {
                if (state.version.get() != startVersion
                        || state.pendingCleanupVersion >= 0L
                        || hasPendingLogoutMarker(prefs, cleanScope)
                        || (writeGuard != null && !writeGuard.canPersist())) {
                    rollbackCommittedValueIfStillPresent(
                            prefs, state, cleanScope, encrypted, null,
                            hasPendingLogoutMarker(prefs, cleanScope), readPendingLogoutTimestamp(prefs, cleanScope),
                            startInvalidation, true);
                    return new ReadOutcome(ReadStatus.INVALID, null, -1L);
                }
                long nextVersion = state.version.incrementAndGet();
                removeLegacyV2IfPresent(prefs, cleanScope);
                return legacyRecord.isUsable(nowMs, marginMs)
                        ? new ReadOutcome(ReadStatus.FOUND, legacyRecord, nextVersion, false)
                        : new ReadOutcome(ReadStatus.WITHIN_MARGIN, null, nextVersion, false);
            }
            if (persistHook != DEFAULT_PERSIST_HOOK) {
                rollbackCommittedValueIfStillPresent(
                        prefs, state, cleanScope, encrypted, null,
                        hasPendingLogoutMarker(prefs, cleanScope), readPendingLogoutTimestamp(prefs, cleanScope),
                        startInvalidation, false);
            }
            // Storage commit failed: preserve valid v2 record unless invalidated concurrently.
            if (state.version.get() != startVersion
                    || state.pendingCleanupVersion >= 0L
                    || hasPendingLogoutMarker(prefs, cleanScope)
                    || (writeGuard != null && !writeGuard.canPersist())) {
                return new ReadOutcome(ReadStatus.INVALID, null, -1L);
            }
        }
        return legacyRecord.isUsable(nowMs, marginMs)
                ? new ReadOutcome(ReadStatus.FOUND, legacyRecord, startVersion, true)
                : new ReadOutcome(ReadStatus.WITHIN_MARGIN, null, startVersion, true);
    }

    @Nullable
    private String encrypt(@NonNull String scope, @NonNull SessionRecord record) {
        // Bounded to at most one recovery retry (2 attempts total):
        //  - Confirmed KeyPermanentlyInvalidatedException -> invalidateKey() and retry once.
        //  - Ambiguous InvalidKeyException / UnrecoverableKeyException -> refreshKeyHandle()
        //    ONLY (never delete shared alias) and retry once.
        // KeyProvider calls execute outside cryptoLock so a slow Keystore lookup for one
        // operation never blocks concurrent encrypt/decrypt operations on other accounts.
        byte[] plaintext;
        try {
            JSONObject json = new JSONObject();
            json.put("v", PAYLOAD_VERSION);
            json.put("scope", scope);
            json.put("uid", record.uid);
            json.put("token", record.token);
            json.put("exp", record.expiresAtMs);
            plaintext = json.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            FileLog.e("EveSecureSessionStore: session serialization failed");
            return null;
        }

        for (int attempt = 0; attempt < 2; attempt++) {
            SecretKey key = keyProvider.getOrCreateKey();
            if (key == null) {
                return null;
            }
            try {
                byte[] iv;
                byte[] ciphertext;
                synchronized (cryptoLock) {
                    Cipher cipher = cipherProvider.getCipher(CIPHER_TRANSFORMATION);
                    cipher.init(Cipher.ENCRYPT_MODE, key);
                    iv = cipher.getIV();
                    if (iv == null || iv.length < MIN_IV_BYTES || iv.length > MAX_IV_BYTES) {
                        return null;
                    }
                    cipher.updateAAD(buildAad(scope, record.uid));
                    ciphertext = cipher.doFinal(plaintext);
                }

                byte[] combined = new byte[1 + iv.length + ciphertext.length];
                combined[0] = (byte) iv.length;
                System.arraycopy(iv, 0, combined, 1, iv.length);
                System.arraycopy(ciphertext, 0, combined, 1 + iv.length, ciphertext.length);
                return PAYLOAD_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP);
            } catch (Throwable e) {
                if (isPermanentlyInvalidatedError(e)) {
                    keyProvider.invalidateKey();
                    if (attempt == 0) {
                        continue;
                    }
                } else if (isAmbiguousKeyHandleError(e)) {
                    keyProvider.refreshKeyHandle();
                    if (attempt == 0) {
                        continue;
                    }
                }
                FileLog.e("EveSecureSessionStore: session encryption failed");
                return null;
            }
        }
        return null;
    }

    private enum DecryptStatus {
        OK,
        CORRUPT_PAYLOAD,
        TAG_MISMATCH,
        KEY_MISSING,
        KEY_INVALIDATED,
        KEY_UNAVAILABLE
    }

    private static final class DecryptOutcome {
        final DecryptStatus status;
        @Nullable
        final SessionRecord record;

        DecryptOutcome(@NonNull DecryptStatus status, @Nullable SessionRecord record) {
            this.status = status;
            this.record = record;
        }
    }

    private static long parseStrictPositiveLong(@NonNull JSONObject json, @NonNull String key) {
        if (!json.has(key) || json.isNull(key)) {
            return -1L;
        }
        Object raw = json.opt(key);
        if (raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
            long val = ((Number) raw).longValue();
            return val > 0L ? val : -1L;
        }
        if (raw instanceof Double || raw instanceof Float) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d <= 0.0 || d > Long.MAX_VALUE || Math.rint(d) != d) {
                return -1L;
            }
            return (long) d;
        }
        return -1L;
    }

    @NonNull
    private DecryptOutcome decrypt(@NonNull String scope, @NonNull String expectedUid, @Nullable String encoded) {
        if (encoded == null || !encoded.startsWith(PAYLOAD_PREFIX)) {
            return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
        }
        byte[] combined;
        try {
            combined = Base64.decode(encoded.substring(PAYLOAD_PREFIX.length()), Base64.NO_WRAP);
        } catch (IllegalArgumentException badBase64) {
            return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
        }
        if (combined == null || combined.length < 1 + MIN_IV_BYTES + 16) {
            return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
        }
        int ivLen = combined[0] & 0xFF;
        if (ivLen < MIN_IV_BYTES || ivLen > MAX_IV_BYTES || combined.length <= 1 + ivLen + 16) {
            return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
        }
        byte[] iv = new byte[ivLen];
        byte[] ciphertext = new byte[combined.length - 1 - ivLen];
        System.arraycopy(combined, 1, iv, 0, ivLen);
        System.arraycopy(combined, 1 + ivLen, ciphertext, 0, ciphertext.length);

        // Bounded to at most one stale key-handle refresh retry (2 attempts total).
        // KeyProvider calls execute outside cryptoLock to avoid blocking unrelated accounts.
        for (int attempt = 0; attempt < 2; attempt++) {
            KeyLookupResult lookup = keyProvider.lookupExistingKey();
            if (lookup.status == KeyLookupStatus.UNAVAILABLE) {
                return new DecryptOutcome(DecryptStatus.KEY_UNAVAILABLE, null);
            }
            if (lookup.status == KeyLookupStatus.MISSING) {
                return new DecryptOutcome(DecryptStatus.KEY_MISSING, null);
            }
            if (lookup.status == KeyLookupStatus.INVALIDATED || lookup.key == null) {
                return new DecryptOutcome(DecryptStatus.KEY_INVALIDATED, null);
            }
            SecretKey key = lookup.key;
            try {
                byte[] plaintext;
                synchronized (cryptoLock) {
                    Cipher cipher = cipherProvider.getCipher(CIPHER_TRANSFORMATION);
                    cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                    cipher.updateAAD(buildAad(scope, expectedUid));
                    plaintext = cipher.doFinal(ciphertext);
                }
                JSONObject json = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
                if (json.optInt("v", 0) != PAYLOAD_VERSION) {
                    return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
                }
                String storedScope = json.optString("scope", "").trim();
                String storedUid = json.optString("uid", "").trim();
                String storedToken = json.optString("token", "").trim();
                long storedExp = parseStrictPositiveLong(json, "exp");
                if (!scope.equals(storedScope) || !expectedUid.equals(storedUid)
                        || storedToken.isEmpty() || storedExp <= 0L) {
                    return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
                }
                return new DecryptOutcome(DecryptStatus.OK, new SessionRecord(storedToken, storedUid, storedExp));
            } catch (AEADBadTagException tagMismatch) {
                // Tag failure can be tampering, copied blob, or mismatched caller UID; do NOT wipe device-wide key.
                return new DecryptOutcome(DecryptStatus.TAG_MISMATCH, null);
            } catch (Throwable secErr) {
                if (isPermanentlyInvalidatedError(secErr)) {
                    return new DecryptOutcome(DecryptStatus.KEY_INVALIDATED, null);
                }
                if (isAmbiguousKeyHandleError(secErr)) {
                    keyProvider.refreshKeyHandle();
                    if (attempt == 0) {
                        continue;
                    }
                    // Ambiguous error after handle refresh: fail closed WITHOUT deleting ciphertext or alias.
                    return new DecryptOutcome(DecryptStatus.KEY_UNAVAILABLE, null);
                }
                if (secErr instanceof NoSuchAlgorithmException
                        || secErr instanceof NoSuchPaddingException
                        || secErr instanceof NoSuchProviderException) {
                    // Provider/algorithm unavailability is NOT proof of corrupt ciphertext.
                    return new DecryptOutcome(DecryptStatus.KEY_UNAVAILABLE, null);
                }
                if (secErr instanceof GeneralSecurityException) {
                    return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
                }
                if (secErr instanceof RuntimeException && !(secErr instanceof IllegalArgumentException)) {
                    // Provider/runtime exceptions (e.g., ProviderException) are treated as transient.
                    return new DecryptOutcome(DecryptStatus.KEY_UNAVAILABLE, null);
                }
                return new DecryptOutcome(DecryptStatus.CORRUPT_PAYLOAD, null);
            }
        }
        return new DecryptOutcome(DecryptStatus.KEY_UNAVAILABLE, null);
    }

    static boolean isPermanentlyInvalidatedError(@NonNull Throwable err) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && err instanceof KeyPermanentlyInvalidatedException;
    }

    static boolean isAmbiguousKeyHandleError(@NonNull Throwable err) {
        if (isPermanentlyInvalidatedError(err)) {
            return false;
        }
        return err instanceof UnrecoverableKeyException || err instanceof InvalidKeyException;
    }
}
