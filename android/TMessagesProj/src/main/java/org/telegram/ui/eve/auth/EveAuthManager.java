package org.telegram.ui.eve.auth;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.ClearCredentialException;
import androidx.credentials.exceptions.GetCredentialCancellationException;
import androidx.credentials.exceptions.GetCredentialException;
import androidx.credentials.exceptions.NoCredentialException;

import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInClient;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.AuthCredential;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseAuthUserCollisionException;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.GoogleAuthProvider;
import com.google.firebase.auth.UserInfo;
import com.google.firebase.auth.UserProfileChangeRequest;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.BasePermissionsActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.net.URLDecoder;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Central EVE Authentication & Session Manager powered exclusively by Firebase Authentication,
 * Android Credential Manager (3-stage Google Sign-In with explicit account-picker fallback),
 * and the EVE Cloudflare Worker / D1 backend.
 *
 * Security invariants:
 *  - Never logs passwords, full Firebase ID tokens, OAuth tokens, or private keys.
 *  - Always requests fresh Firebase ID tokens (getIdToken(true)) for cloud profile synchronization.
 *  - Never fakes an EVE ID or marks cloud sync successful on failure.
 *  - Queues safe automatic connectivity retry when offline without blocking EVE Home navigation.
 */
public final class EveAuthManager {

    private static final String PREFS_NAME = "eve_auth_session";
    private static final String KEY_CACHED_PROFILE = "cached_profile_json";
    private static final String KEY_ACCOUNT_PROFILE_PREFIX = "account_profile_json_";
    private static final String KEY_STUDENT_JWT_PREFIX = "student_jwt_v2_";
    private static final String KEY_STUDENT_JWT_EXP_PREFIX = "student_jwt_exp_v2_";
    private static final String KEY_STUDENT_JWT_UID_PREFIX = "student_jwt_uid_v2_";
    private static final String KEY_PENDING_DELETE_CLEANUP_PREFIX = "pending_delete_cleanup_v1_";
    private static final String LEGACY_KEY_STUDENT_JWT_PREFIX = "student_jwt_v1_";
    private static final String LEGACY_KEY_STUDENT_JWT_EXP_PREFIX = "student_jwt_exp_v1_";
    private static final String LEGACY_KEY_STUDENT_JWT_UID_PREFIX = "student_jwt_uid_v1_";
    private static final long STUDENT_JWT_REFRESH_MARGIN_MS = 120_000L;
    private static final long STUDENT_AUTH_COOLDOWN_MS = 30_000L;
    private static final long MTPROTO_PROOF_TIMEOUT_SECONDS = 8L;

    public interface TelegramProofProvider {
        @NonNull
        String requestInitData(int account, @NonNull String expectedTgUserId) throws EveBackendClient.BackendException;
    }

    private static volatile EveAuthManager instance;

    private static final class StudentTokenRecord {
        final String token;
        final String uid;
        final long expiresAtMs;

        StudentTokenRecord(String token, String uid, long expiresAtMs) {
            this.token = token != null ? token : "";
            this.uid = uid != null ? uid : "";
            this.expiresAtMs = expiresAtMs;
        }

        boolean isUsable(long nowMs, long marginMs) {
            return !token.isEmpty() && !uid.isEmpty() && (expiresAtMs <= 0L || nowMs < (expiresAtMs - marginMs));
        }

        boolean matchesOwner(@NonNull String expectedUid) {
            return !expectedUid.isEmpty() && expectedUid.equals(uid);
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<SessionListener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, StudentTokenRecord> studentTokenCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, EveUserProfile> accountProfileCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> studentSessionLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> studentAuthRetryAfterMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, java.util.concurrent.atomic.AtomicLong> accountGenerations = new ConcurrentHashMap<>();
    private final AtomicBoolean syncInFlight = new AtomicBoolean(false);
    private volatile EveBackendClient backendClient;
    private volatile TelegramProofProvider telegramProofProvider;

    public void setTelegramProofProviderForTest(@Nullable TelegramProofProvider provider) {
        this.telegramProofProvider = provider;
    }

    public void resetAuthCooldownForTest(@NonNull String scope) {
        studentAuthRetryAfterMs.remove(scope);
    }

    /**
     * Extracts {@code tgWebAppData} strictly from a Telegram Mini App URL fragment.
     * Rejects empty/malformed URLs, query-string-only transport, and duplicate keys.
     */
    @NonNull
    public static String extractTgWebAppDataFromUrl(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "";
        }
        int hashIdx = rawUrl.indexOf('#');
        if (hashIdx < 0 || hashIdx >= rawUrl.length() - 1) {
            return "";
        }
        String fragment = rawUrl.substring(hashIdx + 1);
        String[] pairs = fragment.split("&");
        String extracted = "";
        int matchCount = 0;
        for (String pair : pairs) {
            int eqIdx = pair.indexOf('=');
            if (eqIdx <= 0) {
                continue;
            }
            String key = pair.substring(0, eqIdx).trim();
            if ("tgWebAppData".equals(key)) {
                matchCount++;
                if (matchCount > 1) {
                    return "";
                }
                String encoded = pair.substring(eqIdx + 1);
                try {
                    extracted = URLDecoder.decode(encoded, "UTF-8").trim();
                } catch (Throwable ignored) {
                    return "";
                }
            }
        }
        return matchCount == 1 ? extracted : "";
    }

    /**
     * Builds the official MTProto {@code messages.requestMainWebView} request for a
     * BotFather-configured Main Mini App. Does not pass a client-supplied URL.
     */
    @NonNull
    public static TLRPC.TL_messages_requestMainWebView buildMainWebViewRequest(@NonNull TLRPC.InputUser inputBot) {
        TLRPC.TL_messages_requestMainWebView webReq = new TLRPC.TL_messages_requestMainWebView();
        webReq.flags = 0;
        webReq.compact = false;
        webReq.fullscreen = false;
        webReq.peer = new TLRPC.TL_inputPeerEmpty();
        webReq.bot = inputBot;
        webReq.platform = "android";
        return webReq;
    }

    /**
     * Validates structural integrity and expected Telegram account binding of raw
     * {@code initData} before sending it to the Worker. Cryptographic HMAC-SHA256
     * verification and replay protection are enforced strictly server-side.
     */
    @NonNull
    public static String validateTelegramInitDataProof(@Nullable String rawInitData, @NonNull String expectedTgUserId) {
        String cleanExpected = safeTrim(expectedTgUserId);
        if (cleanExpected.isEmpty() || !cleanExpected.matches("^[1-9]\\d{0,15}$")) {
            return "IDENTITY_MISMATCH";
        }
        String initData = safeTrim(rawInitData);
        if (initData.isEmpty()) {
            return "EMPTY_PROOF";
        }
        String[] pairs = initData.split("&");
        java.util.HashSet<String> seenKeys = new java.util.HashSet<>();
        String hash = "";
        String authDateRaw = "";
        String userJsonRaw = "";
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                return "MALFORMED_PROOF";
            }
            int eqIdx = pair.indexOf('=');
            if (eqIdx <= 0) {
                return "MALFORMED_PROOF";
            }
            String key;
            String value;
            try {
                key = URLDecoder.decode(pair.substring(0, eqIdx), "UTF-8").trim();
                value = URLDecoder.decode(pair.substring(eqIdx + 1), "UTF-8");
            } catch (Throwable ignored) {
                return "MALFORMED_PROOF";
            }
            if (key.isEmpty() || !seenKeys.add(key)) {
                return "MALFORMED_PROOF";
            }
            if ("hash".equals(key)) {
                hash = value.trim().toLowerCase(java.util.Locale.US);
            } else if ("auth_date".equals(key)) {
                authDateRaw = value.trim();
            } else if ("user".equals(key)) {
                userJsonRaw = value;
            }
        }
        if (!hash.matches("^[0-9a-f]{64}$")) {
            return "MALFORMED_PROOF";
        }
        if (!authDateRaw.matches("^\\d{1,12}$")) {
            return "MALFORMED_PROOF";
        }
        try {
            long authDate = Long.parseLong(authDateRaw);
            if (authDate <= 0L) {
                return "MALFORMED_PROOF";
            }
        } catch (NumberFormatException ignored) {
            return "MALFORMED_PROOF";
        }
        if (userJsonRaw.isEmpty()) {
            return "MALFORMED_PROOF";
        }
        try {
            JSONObject userObj = new JSONObject(userJsonRaw);
            long proofUserId = userObj.optLong("id", -1L);
            if (proofUserId <= 0L) {
                return "MALFORMED_PROOF";
            }
            if (!cleanExpected.equals(String.valueOf(proofUserId))) {
                return "IDENTITY_MISMATCH";
            }
        } catch (Throwable ignored) {
            return "MALFORMED_PROOF";
        }
        return "";
    }

    @NonNull
    public static String resolveStudentAuthConfigError(
            @Nullable String rawBotUsername,
            @Nullable String rawWebAppUrl) {
        String botUsername = safeTrim(rawBotUsername).replaceFirst("^@+", "");
        String webAppUrl = safeTrim(rawWebAppUrl);
        if (botUsername.isEmpty() || !botUsername.matches("^[a-zA-Z][a-zA-Z0-9_]{4,31}$")) {
            return "TELEGRAM_AUTH_NOT_CONFIGURED";
        }
        if (!webAppUrl.startsWith("https://")) {
            return "TELEGRAM_AUTH_NOT_CONFIGURED";
        }
        return "";
    }

    private void ensureProofRequestStillCurrent(
            int account,
            @NonNull String capturedScope,
            long capturedGeneration,
            @NonNull String expectedTgUserId) throws EveBackendClient.BackendException {
        if (capturedGeneration != getAccountGeneration(account)
                || !capturedScope.equals(resolveAccountScopeKey(account))
                || !expectedTgUserId.equals(safeTrim(EveTelegramSessionManager.getInstance().getLinkedTelegramUserId(account)))) {
            throw new EveBackendClient.BackendException(
                    409, "/api/auth/telegram-student-session", "ACCOUNT_CHANGED",
                    EveBackendClient.ErrorKind.SESSION_CONFLICT, "Account changed during Telegram verification.");
        }
    }

    private void cancelMtprotoRequestQuietly(int account, int reqId) {
        if (reqId == 0) {
            return;
        }
        try {
            ConnectionsManager.getInstance(account).cancelRequest(reqId, false);
        } catch (Throwable ignored) {
        }
    }

    @NonNull
    private String acquireTelegramInitDataProof(
            int account,
            @NonNull String capturedScope,
            long capturedGeneration,
            @NonNull String expectedTgUserId)
            throws EveBackendClient.BackendException {
        TelegramProofProvider override = this.telegramProofProvider;
        if (override != null) {
            String proof = override.requestInitData(account, expectedTgUserId);
            if (proof == null || proof.trim().isEmpty()) {
                throw new EveBackendClient.BackendException(
                        401, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_REQUIRED",
                        EveBackendClient.ErrorKind.UNAUTHORIZED, "Verified Telegram proof is unavailable.");
            }
            return proof.trim();
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new EveBackendClient.BackendException(
                    500, "/api/auth/telegram-student-session", "PROOF_MAIN_THREAD_FORBIDDEN",
                    EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, "Authentication proof cannot run on the UI thread.");
        }
        EveBackendClient.AppConfigResult cfg = null;
        try {
            cfg = org.telegram.ui.eve.exams.EveExamRepository.getInstance().getCachedAppConfig();
        } catch (Throwable ignored) {
        }
        String botUsername = cfg != null ? safeTrim(cfg.telegramAuthBotUsername).replaceFirst("^@+", "") : "";
        String webAppUrl = cfg != null ? safeTrim(cfg.telegramAuthWebAppUrl) : "";
        if (!resolveStudentAuthConfigError(botUsername, webAppUrl).isEmpty()) {
            // First-launch path: fetch public unauthenticated /api/app-config once so auth
            // never depends on a cache that could only be populated post-authentication.
            try {
                EveBackendClient.AppConfigResult fresh = backendClient.fetchPublicAppConfig();
                if (fresh != null) {
                    try {
                        org.telegram.ui.eve.exams.EveExamRepository.getInstance().updateCachedAppConfig(fresh.toJson());
                    } catch (Throwable ignored) {
                    }
                    botUsername = safeTrim(fresh.telegramAuthBotUsername).replaceFirst("^@+", "");
                    webAppUrl = safeTrim(fresh.telegramAuthWebAppUrl);
                }
            } catch (EveBackendClient.BackendException fetchErr) {
                throw fetchErr;
            } catch (Throwable ignored) {
            }
        }
        if (!resolveStudentAuthConfigError(botUsername, webAppUrl).isEmpty()) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_AUTH_NOT_CONFIGURED",
                    EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR,
                    "Telegram verification bot is not configured yet. Please try again later or update the app.");
        }
        ensureProofRequestStillCurrent(account, capturedScope, capturedGeneration, expectedTgUserId);

        final AtomicReference<TLRPC.User> resolvedBot = new AtomicReference<>();
        final AtomicReference<String> resolveErr = new AtomicReference<>();
        final CountDownLatch resolveLatch = new CountDownLatch(1);
        TLRPC.TL_contacts_resolveUsername resolveReq = new TLRPC.TL_contacts_resolveUsername();
        resolveReq.username = botUsername;
        final int resolveReqId = ConnectionsManager.getInstance(account).sendRequest(resolveReq, (response, error) -> {
            if (error != null || !(response instanceof TLRPC.TL_contacts_resolvedPeer)) {
                resolveErr.set("Could not resolve verification bot.");
            } else {
                TLRPC.TL_contacts_resolvedPeer peer = (TLRPC.TL_contacts_resolvedPeer) response;
                if (peer.users != null) {
                    for (int i = 0; i < peer.users.size(); i++) {
                        TLRPC.User u = peer.users.get(i);
                        if (u != null && u.bot) {
                            resolvedBot.set(u);
                            break;
                        }
                    }
                }
                if (resolvedBot.get() == null) {
                    resolveErr.set("Verification bot account is unavailable.");
                }
            }
            resolveLatch.countDown();
        });
        boolean resolvedOk;
        boolean interrupted = false;
        try {
            resolvedOk = resolveLatch.await(MTPROTO_PROOF_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            interrupted = true;
            resolvedOk = false;
        }
        if (!resolvedOk) {
            cancelMtprotoRequestQuietly(account, resolveReqId);
        }
        if (interrupted) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_CANCELLED",
                    EveBackendClient.ErrorKind.NETWORK_TIMEOUT, "Telegram verification was cancelled.");
        }
        TLRPC.User botUser = resolvedBot.get();
        if (!resolvedOk || botUser == null) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_UNAVAILABLE",
                    EveBackendClient.ErrorKind.NETWORK_TIMEOUT,
                    resolveErr.get() != null ? resolveErr.get() : "Telegram verification timed out.");
        }
        ensureProofRequestStillCurrent(account, capturedScope, capturedGeneration, expectedTgUserId);
        if (!botUser.bot_has_main_app) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_MAIN_APP_DISABLED",
                    EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR,
                    "Verification Mini App is not enabled for this bot yet.");
        }
        MessagesController.getInstance(account).putUser(botUser, false);
        TLRPC.InputUser inputBot = MessagesController.getInstance(account).getInputUser(botUser);
        if (inputBot == null || inputBot instanceof TLRPC.TL_inputUserEmpty) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_UNAVAILABLE",
                    EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, "Verification bot handle is unavailable.");
        }

        final AtomicReference<String> webViewUrlRef = new AtomicReference<>();
        final AtomicReference<String> webErrRef = new AtomicReference<>();
        final CountDownLatch webLatch = new CountDownLatch(1);
        TLRPC.TL_messages_requestMainWebView webReq = buildMainWebViewRequest(inputBot);
        final int webReqId = ConnectionsManager.getInstance(account).sendRequest(webReq, (response, error) -> {
            if (error != null) {
                webErrRef.set(error.text != null ? error.text : "RPC_ERROR");
            } else if (response instanceof TLRPC.TL_webViewResultUrl) {
                TLRPC.TL_webViewResultUrl urlRes = (TLRPC.TL_webViewResultUrl) response;
                if (urlRes.url != null && !urlRes.url.isEmpty()) {
                    webViewUrlRef.set(urlRes.url);
                }
            }
            webLatch.countDown();
        });
        boolean webOk;
        boolean webInterrupted = false;
        try {
            webOk = webLatch.await(MTPROTO_PROOF_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            webInterrupted = true;
            webOk = false;
        }
        if (!webOk) {
            cancelMtprotoRequestQuietly(account, webReqId);
        }
        if (webInterrupted) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_CANCELLED",
                    EveBackendClient.ErrorKind.NETWORK_TIMEOUT, "Telegram verification was cancelled.");
        }
        ensureProofRequestStillCurrent(account, capturedScope, capturedGeneration, expectedTgUserId);
        if (!webOk) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_UNAVAILABLE",
                    EveBackendClient.ErrorKind.NETWORK_TIMEOUT, "Telegram verification timed out.");
        }
        if (webErrRef.get() != null) {
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_UNAVAILABLE",
                    EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, "Could not open verification Mini App.");
        }
        String initData = extractTgWebAppDataFromUrl(webViewUrlRef.get());
        String validationError = validateTelegramInitDataProof(initData, expectedTgUserId);
        if (!validationError.isEmpty()) {
            if ("IDENTITY_MISMATCH".equals(validationError)) {
                throw new EveBackendClient.BackendException(
                        409, "/api/auth/telegram-student-session", "IDENTITY_MISMATCH",
                        EveBackendClient.ErrorKind.SESSION_CONFLICT, "Verified Telegram proof does not match the active account.");
            }
            throw new EveBackendClient.BackendException(
                    503, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_UNAVAILABLE",
                    EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR, "Could not obtain signed Telegram verification proof.");
        }
        return initData;
    }

    private EveBackendClient.StudentSessionResponse fetchVerifiedStudentSession(
            int account,
            @NonNull String capturedScope,
            @NonNull String capturedTgUserId,
            @Nullable String displayName,
            @Nullable String username,
            @Nullable String phone,
            @Nullable String photoUrl,
            @Nullable String category,
            @Nullable Boolean pwd,
            @Nullable String appVersion,
            boolean bypassCooldown) throws EveBackendClient.BackendException {
        long now = System.currentTimeMillis();
        Long retryAfter = studentAuthRetryAfterMs.get(capturedScope);
        if (!bypassCooldown && retryAfter != null && now < retryAfter.longValue()) {
            throw new EveBackendClient.BackendException(
                    429, "/api/auth/telegram-student-session", "AUTH_RETRY_COOLDOWN",
                    EveBackendClient.ErrorKind.RATE_LIMITED,
                    "Verification temporarily paused. Please wait a moment and try again.");
        }
        long capturedGeneration = getAccountGeneration(account);
        try {
            String initDataProof = acquireTelegramInitDataProof(account, capturedScope, capturedGeneration, capturedTgUserId);
            ensureProofRequestStillCurrent(account, capturedScope, capturedGeneration, capturedTgUserId);
            EveBackendClient.StudentSessionResponse resp = backendClient.fetchTelegramStudentSession(
                    initDataProof, capturedTgUserId, displayName, username,
                    phone, photoUrl, category, pwd, appVersion);
            studentAuthRetryAfterMs.remove(capturedScope);
            return resp;
        } catch (EveBackendClient.BackendException be) {
            if (be.kind == EveBackendClient.ErrorKind.ACCOUNT_DISABLED
                    || be.kind == EveBackendClient.ErrorKind.UPGRADE_REQUIRED
                    || be.kind == EveBackendClient.ErrorKind.UNAUTHORIZED
                    || "TELEGRAM_AUTH_NOT_CONFIGURED".equalsIgnoreCase(be.serverCode)
                    || "TELEGRAM_MAIN_APP_DISABLED".equalsIgnoreCase(be.serverCode)) {
                studentAuthRetryAfterMs.put(capturedScope, System.currentTimeMillis() + STUDENT_AUTH_COOLDOWN_MS);
            }
            throw be;
        }
    }

    public long getAccountGeneration(int account) {
        java.util.concurrent.atomic.AtomicLong gen = accountGenerations.get(account);
        return gen != null ? gen.get() : 0L;
    }

    public long bumpAccountGeneration(int account) {
        return accountGenerations.computeIfAbsent(account, k -> new java.util.concurrent.atomic.AtomicLong(0L)).incrementAndGet();
    }

    private void bumpAllAccountGenerations() {
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            bumpAccountGeneration(i);
        }
    }

    @Nullable
    private FirebaseAuth firebaseAuth;
    @Nullable
    private volatile EveUserProfile cachedProfile;
    @NonNull
    private volatile EveAuthCoordinator.SyncState currentSyncState = EveAuthCoordinator.SyncState.SIGNED_IN;
    @NonNull
    private volatile String lastSyncDiagnostic = "";
    @Nullable
    private volatile AuthCredential pendingLinkCredential;
    @Nullable
    private volatile String pendingLinkEmail;
    private volatile boolean initialized;
    private volatile boolean cachedProfileLoaded;
    private volatile long launchCreateStartElapsedMs;
    private volatile boolean offlineRetryQueued;
    @Nullable
    private ConnectivityManager.NetworkCallback connectivityCallback;
    @Nullable
    private NotificationCenter.NotificationCenterDelegate activeGoogleResultObserver;
    private volatile String lastSyncedStudentSignature = "";

    public interface AuthCallback {
        void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome);
        void onError(@NonNull String message, boolean accountDisabled);
    }

    public interface SimpleCallback {
        void onSuccess(@NonNull String message);
        void onError(@NonNull String message);
    }

    public interface TokenCallback {
        void onToken(@Nullable String token, @Nullable String errorMessage);
    }

    public interface AdminSessionVerifyCallback {
        void onVerified(@NonNull EveBackendClient.AuthMeResponse response);
        void onRevoked(@NonNull String reason);
        void onTransientError(@NonNull String message);
    }

    public interface SessionListener {
        void onSessionChanged(
                boolean authenticated,
                @Nullable EveUserProfile profile,
                @NonNull EveAuthCoordinator.SyncState syncState,
                @NonNull String diagnosticMessage);
    }

    private final FirebaseAuth.AuthStateListener authStateListener = auth -> {
        FirebaseUser user = auth.getCurrentUser();
        final int activeAccount = UserConfig.selectedAccount;
        if (user == null) {
            if (isSessionMatchedForAccount(activeAccount)) {
                EveUserProfile studentProfile = resolveCachedProfileForAccount(activeAccount);
                notifyListeners(true, studentProfile, currentSyncState, lastSyncDiagnostic);
                return;
            }
            cachedProfile = null;
            currentSyncState = EveAuthCoordinator.SyncState.SIGNED_IN;
            lastSyncDiagnostic = "";
            unregisterConnectivityRetry();
            notifyListeners(false, null, currentSyncState, "");
        } else {
            if (!isFirebaseGoogleMatchedForAccount(activeAccount)) {
                EveUserProfile studentProfile = resolveCachedProfileForAccount(activeAccount);
                if (studentProfile != null && isSessionMatchedForAccount(activeAccount)) {
                    notifyListeners(true, studentProfile, currentSyncState, lastSyncDiagnostic);
                } else {
                    notifyListeners(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");
                }
                return;
            }
            EveUserProfile profile = resolveCachedProfileForAccount(activeAccount);
            if (profile == null || !user.getUid().equals(profile.uid)) {
                profile = buildLocalProfile(user, null);
                saveCachedProfileForAccount(activeAccount, profile);
            } else {
                cachedProfile = profile;
            }
            if (profile.syncedWithBackend && !profile.eveId.isEmpty()) {
                currentSyncState = EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED;
            }
            notifyListeners(true, profile, currentSyncState, lastSyncDiagnostic);
        }
    };

    private EveAuthManager() {
        this.backendClient = new EveBackendClient();
    }

    public void setBackendClientForTest(@NonNull EveBackendClient customClient) {
        this.backendClient = customClient;
    }

    public static EveAuthManager getInstance() {
        EveAuthManager local = instance;
        if (local == null) {
            synchronized (EveAuthManager.class) {
                local = instance;
                if (local == null) {
                    local = new EveAuthManager();
                    instance = local;
                }
            }
        }
        return local;
    }

    public void onLaunchCreatePrewarm() {
        if (launchCreateStartElapsedMs == 0L) {
            launchCreateStartElapsedMs = android.os.SystemClock.elapsedRealtime();
            FileLog.d("[EVE_STARTUP] launch_onCreate_start");
        }
        prewarmAsync();
        org.telegram.ui.eve.exams.EveExamRepository.getInstance();
    }

    public long getLaunchCreateStartElapsedMs() {
        return launchCreateStartElapsedMs;
    }

    public void prewarmAsync() {
        if (initialized) {
            return;
        }
        ioExecutor.execute(() -> {
            ensureCachedProfileLoaded();
            ensureInitialized();
        });
    }

    private void ensureCachedProfileLoaded() {
        if (cachedProfileLoaded || initialized) {
            return;
        }
        synchronized (this) {
            if (cachedProfileLoaded || initialized) {
                return;
            }
            try {
                Context appContext = ApplicationLoader.applicationContext;
                if (appContext != null) {
                    SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    cachedProfile = EveUserProfile.fromJson(prefs.getString(KEY_CACHED_PROFILE, null));
                    if (cachedProfile != null && cachedProfile.syncedWithBackend && !cachedProfile.eveId.isEmpty()) {
                        currentSyncState = EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED;
                    }
                    cachedProfileLoaded = true;
                }
            } catch (Throwable t) {
                FileLog.e("EveAuthManager: cached profile load failed", t);
            }
        }
    }

    public void schedulePostFirstFrameRefresh(
            @Nullable android.view.View rootView,
            @Nullable Runnable onSessionInvalidated) {
        Runnable runAfterFirstFrame = () -> {
            long startMs = launchCreateStartElapsedMs;
            if (startMs > 0L) {
                long delta = Math.max(0L, android.os.SystemClock.elapsedRealtime() - startMs);
                FileLog.d("[EVE_STARTUP] first_frame_ms=" + delta);
            }
            ioExecutor.execute(() -> {
                final int account = UserConfig.selectedAccount;
                retryPendingDeletedOwnerCleanups();
                boolean realTelegram = EveTelegramSessionManager.getInstance().isRealMtprotoSession(account);
                if (!realTelegram) {
                    clearCachedProfile(true);
                    if (onSessionInvalidated != null) {
                        mainHandler.post(onSessionInvalidated);
                    }
                    return;
                }
                ensureInitialized();
                if (isSignedInAccount()) {
                    if (isFirebaseGoogleMatchedForAccount(account)) {
                        EveUserProfile cached = resolveCachedProfileForAccount(account);
                        if (!org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(cached)) {
                            // Never leave a non-admin Google session lingering; revert silently to student session.
                            lockAdminSessionAndRestoreStudent(ApplicationLoader.applicationContext, account, null);
                            return;
                        }
                    }
                    mainHandler.post(this::refreshSessionSilentlyIfSignedIn);
                } else {
                    ensureStudentSessionSilently(account, null);
                }
            });
        };
        if (rootView != null && rootView.getViewTreeObserver() != null && rootView.getViewTreeObserver().isAlive()) {
            final android.view.ViewTreeObserver vto = rootView.getViewTreeObserver();
            vto.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                private boolean dispatched = false;

                @Override
                public boolean onPreDraw() {
                    if (dispatched) {
                        return true;
                    }
                    dispatched = true;
                    try {
                        android.view.ViewTreeObserver current = rootView.getViewTreeObserver();
                        if (current != null && current.isAlive()) {
                            current.removeOnPreDrawListener(this);
                        }
                    } catch (Throwable ignored) {
                    }
                    mainHandler.post(runAfterFirstFrame);
                    return true;
                }
            });
        } else {
            mainHandler.post(runAfterFirstFrame);
        }
    }

    public synchronized void ensureInitialized() {
        if (initialized) {
            return;
        }
        try {
            Context appContext = ApplicationLoader.applicationContext;
            if (appContext != null) {
                if (FirebaseApp.getApps(appContext).isEmpty()) {
                    FirebaseApp.initializeApp(appContext);
                }
                if (!cachedProfileLoaded) {
                    cachedProfile = resolveCachedProfileForAccount(UserConfig.selectedAccount);
                    if (cachedProfile != null && cachedProfile.syncedWithBackend && !cachedProfile.eveId.isEmpty()) {
                        currentSyncState = EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED;
                    }
                    cachedProfileLoaded = true;
                }
            }
            firebaseAuth = FirebaseAuth.getInstance();
            firebaseAuth.addAuthStateListener(authStateListener);
            initialized = true;
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: Firebase initialization failed", t);
        }
    }

    @Nullable
    public FirebaseUser getCurrentUser() {
        ensureInitialized();
        return firebaseAuth != null ? firebaseAuth.getCurrentUser() : null;
    }

    public boolean isFirebaseSignedInGlobally() {
        FirebaseUser user = getCurrentUser();
        return user != null;
    }

    public boolean isGoogleSignedInGlobally() {
        FirebaseUser user = getCurrentUser();
        return user != null && !user.isAnonymous();
    }

    public boolean hasAnyVerifiedAdminProfileOnDevice() {
        if (org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(cachedProfile)) {
            return true;
        }
        for (EveUserProfile profile : accountProfileCache.values()) {
            if (org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(profile)) {
                return true;
            }
        }
        try {
            Context appContext = ApplicationLoader.applicationContext;
            if (appContext != null) {
                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                    String key = entry.getKey();
                    if (key == null || (!key.startsWith(KEY_ACCOUNT_PROFILE_PREFIX) && !KEY_CACHED_PROFILE.equals(key))) {
                        continue;
                    }
                    Object val = entry.getValue();
                    if (val instanceof String) {
                        EveUserProfile parsed = EveUserProfile.fromJson((String) val);
                        if (org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(parsed)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Nullable
    public String getCurrentFirebaseEmail() {
        FirebaseUser user = getCurrentUser();
        if (user == null || user.isAnonymous()) {
            return null;
        }
        return EveTelegramSessionManager.normalizeEmail(user.getEmail());
    }

    public static String resolveAccountScopeKey(int account) {
        String tgUid = EveTelegramSessionManager.getInstance().getLinkedTelegramUserId(account);
        if (tgUid != null && !tgUid.trim().isEmpty()) {
            return "tg_" + tgUid.trim();
        }
        return "slot_" + account;
    }

    @Nullable
    private EveUserProfile resolveCachedProfileForAccount(int account) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return null;
        }
        String scope = resolveAccountScopeKey(account);
        EveUserProfile mem = accountProfileCache.get(scope);
        if (mem != null) {
            return mem;
        }
        try {
            Context appContext = ApplicationLoader.applicationContext;
            if (appContext != null) {
                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_ACCOUNT_PROFILE_PREFIX + scope, null);
                EveUserProfile parsed = EveUserProfile.fromJson(raw);
                if (parsed != null) {
                    accountProfileCache.put(scope, parsed);
                    return parsed;
                }
                // Legacy fallback: only adopt global KEY_CACHED_PROFILE if its bound email matches this Telegram account.
                EveUserProfile legacy = EveUserProfile.fromJson(prefs.getString(KEY_CACHED_PROFILE, null));
                if (legacy != null) {
                    String boundEmail = tg.getBoundEmailForAccount(account);
                    String legacyEmail = EveTelegramSessionManager.normalizeEmail(legacy.email);
                    if (boundEmail != null && legacyEmail != null && boundEmail.equals(legacyEmail)) {
                        accountProfileCache.put(scope, legacy);
                        return legacy;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Nullable
    private StudentTokenRecord getValidStudentTokenRecord(int account, long marginMs) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return null;
        }
        String tgUid = tg.getLinkedTelegramUserId(account);
        if (tgUid == null || tgUid.trim().isEmpty()) {
            return null;
        }
        String scope = resolveAccountScopeKey(account);
        return getValidStudentTokenRecordForIdentity(account, scope, tgUid.trim(), marginMs);
    }

    @Nullable
    private StudentTokenRecord getValidStudentTokenRecordForIdentity(
            int account,
            @NonNull String expectedScope,
            @NonNull String expectedTgUserId,
            long marginMs) {
        String cleanTgUid = expectedTgUserId.trim();
        if (cleanTgUid.isEmpty() || expectedScope.trim().isEmpty()) {
            return null;
        }
        String expectedUid = "tg:" + cleanTgUid;
        long now = System.currentTimeMillis();
        StudentTokenRecord mem = studentTokenCache.get(expectedScope);
        if (mem != null && mem.isUsable(now, marginMs)) {
            if (mem.matchesOwner(expectedUid)) {
                return mem;
            }
            // Cached token belongs to a different subject; evict it immediately.
            studentTokenCache.remove(expectedScope, mem);
        }
        try {
            Context appContext = ApplicationLoader.applicationContext;
            if (appContext != null) {
                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                if (prefs.contains(LEGACY_KEY_STUDENT_JWT_PREFIX + expectedScope)
                        || prefs.contains(LEGACY_KEY_STUDENT_JWT_EXP_PREFIX + expectedScope)
                        || prefs.contains(LEGACY_KEY_STUDENT_JWT_UID_PREFIX + expectedScope)) {
                    prefs.edit()
                            .remove(LEGACY_KEY_STUDENT_JWT_PREFIX + expectedScope)
                            .remove(LEGACY_KEY_STUDENT_JWT_EXP_PREFIX + expectedScope)
                            .remove(LEGACY_KEY_STUDENT_JWT_UID_PREFIX + expectedScope)
                            .apply();
                }
                String token = prefs.getString(KEY_STUDENT_JWT_PREFIX + expectedScope, null);
                long exp = prefs.getLong(KEY_STUDENT_JWT_EXP_PREFIX + expectedScope, 0L);
                String storedUid = prefs.getString(KEY_STUDENT_JWT_UID_PREFIX + expectedScope, null);
                if (token != null && !token.trim().isEmpty()) {
                    String cleanStoredUid = storedUid != null ? storedUid.trim() : "";
                    // Fail closed: never reconstruct a missing/mismatched token subject from the current slot identity.
                    if (!expectedUid.equals(cleanStoredUid)) {
                        return null;
                    }
                    StudentTokenRecord rec = new StudentTokenRecord(token.trim(), cleanStoredUid, exp);
                    if (rec.isUsable(now, marginMs) && rec.matchesOwner(expectedUid)) {
                        studentTokenCache.put(expectedScope, rec);
                        return rec;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private boolean saveStudentTokenRecord(int account, @NonNull EveBackendClient.StudentSessionResponse resp) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        String tgUid = tg.getLinkedTelegramUserId(account);
        if (tgUid == null || tgUid.trim().isEmpty()) {
            return false;
        }
        String scope = resolveAccountScopeKey(account);
        return saveStudentTokenRecordForIdentity(account, scope, tgUid.trim(), getAccountGeneration(account), resp);
    }

    public boolean saveStudentTokenRecordForIdentity(
            int account,
            @NonNull String capturedScope,
            @NonNull String expectedTgUserId,
            long capturedGeneration,
            @NonNull EveBackendClient.StudentSessionResponse resp) {
        String cleanTgUid = expectedTgUserId.trim();
        String expectedUid = "tg:" + cleanTgUid;
        String respUid = resp.uid != null ? resp.uid.trim() : "";
        String respToken = resp.token != null ? resp.token.trim() : "";
        if (cleanTgUid.isEmpty() || capturedScope.trim().isEmpty() || respToken.isEmpty() || !expectedUid.equals(respUid)) {
            return false;
        }
        if (capturedGeneration != getAccountGeneration(account)) {
            return false;
        }
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        String currentTgUid = tg.getLinkedTelegramUserId(account);
        String currentScope = resolveAccountScopeKey(account);
        if (currentTgUid == null || !cleanTgUid.equals(currentTgUid.trim()) || !capturedScope.equals(currentScope)) {
            return false;
        }
        StudentTokenRecord rec = new StudentTokenRecord(respToken, respUid, resp.expiresAt);
        studentTokenCache.put(capturedScope, rec);
        try {
            Context appContext = ApplicationLoader.applicationContext;
            if (appContext != null) {
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_STUDENT_JWT_PREFIX + capturedScope, rec.token)
                        .putLong(KEY_STUDENT_JWT_EXP_PREFIX + capturedScope, rec.expiresAtMs)
                        .putString(KEY_STUDENT_JWT_UID_PREFIX + capturedScope, rec.uid)
                        .apply();
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** Public test seam to verify real cache + SharedPreferences subject verification on disk reload. */
    @Nullable
    public String readValidStudentTokenForIdentity(
            int account,
            @NonNull String expectedScope,
            @NonNull String expectedTgUserId,
            long marginMs) {
        StudentTokenRecord rec = getValidStudentTokenRecordForIdentity(account, expectedScope, expectedTgUserId, marginMs);
        return rec != null ? rec.token : null;
    }

    public void evictMemoryTokenCacheForTest(@NonNull String scope) {
        studentTokenCache.remove(scope);
    }

    private void clearStudentSessionForAccount(int account) {
        bumpAccountGeneration(account);
        String scope = resolveAccountScopeKey(account);
        String oldUid = getUidForAccountSync(account);
        clearStudentSessionForScope(account, scope, oldUid, account == UserConfig.selectedAccount);
    }

    private boolean clearStudentSessionForScope(
            int account,
            @NonNull String scope,
            @Nullable String ownerUid,
            boolean clearActiveMemory,
            boolean syncCommit) {
        studentTokenCache.remove(scope);
        studentAuthRetryAfterMs.remove(scope);
        accountProfileCache.remove(scope);
        if (clearActiveMemory && account == UserConfig.selectedAccount) {
            cachedProfile = null;
        }
        if (!syncCommit) {
            try {
                org.telegram.ui.eve.premium.EvePremiumRepository.getInstance().clearForOwner(account, scope, ownerUid);
            } catch (Throwable ignored) {
            }
        }
        try {
            Context appContext = ApplicationLoader.applicationContext;
            if (appContext != null) {
                SharedPreferences.Editor editor = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .remove(KEY_STUDENT_JWT_PREFIX + scope)
                        .remove(KEY_STUDENT_JWT_EXP_PREFIX + scope)
                        .remove(KEY_STUDENT_JWT_UID_PREFIX + scope)
                        .remove(LEGACY_KEY_STUDENT_JWT_PREFIX + scope)
                        .remove(LEGACY_KEY_STUDENT_JWT_EXP_PREFIX + scope)
                        .remove(LEGACY_KEY_STUDENT_JWT_UID_PREFIX + scope)
                        .remove(KEY_ACCOUNT_PROFILE_PREFIX + scope);
                if (syncCommit && clearActiveMemory && account == UserConfig.selectedAccount) {
                    editor.remove(KEY_CACHED_PROFILE);
                }
                if (syncCommit) {
                    return editor.commit();
                }
                editor.apply();
                return true;
            }
            return !syncCommit;
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: clearStudentSessionForScope failed", t);
            return false;
        }
    }

    private void clearStudentSessionForScope(
            int account,
            @NonNull String scope,
            @Nullable String ownerUid,
            boolean clearActiveMemory) {
        clearStudentSessionForScope(account, scope, ownerUid, clearActiveMemory, false);
    }

    public boolean isFirebaseGoogleMatchedForAccount(int account) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return false;
        }
        FirebaseUser user = getCurrentUser();
        if (user == null || user.isAnonymous()) {
            return false;
        }
        String boundEmail = tg.getBoundEmailForAccount(account);
        String fbEmail = EveTelegramSessionManager.normalizeEmail(user.getEmail());
        return boundEmail != null && fbEmail != null && boundEmail.equals(fbEmail);
    }

    public boolean isSessionMatchedForAccount(int account) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return false;
        }
        if (isFirebaseGoogleMatchedForAccount(account)) {
            return true;
        }
        if (getValidStudentTokenRecord(account, 0L) != null) {
            return true;
        }
        EveUserProfile cached = resolveCachedProfileForAccount(account);
        return cached != null
                && cached.uid != null
                && !cached.uid.isEmpty()
                && ("telegram_student".equalsIgnoreCase(cached.authProvider)
                || "anonymous".equalsIgnoreCase(cached.authProvider));
    }

    public void onActiveTelegramAccountChanged(int account) {
        // Invalidate ALL in-flight async auth/profile/token callbacks from prior owners
        // (including across A -> B -> A transitions on the same slot).
        bumpAllAccountGenerations();
        lastSyncedStudentSignature = "";
        syncInFlight.set(false);
        unregisterConnectivityRetry();
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().onAccountChanged();
        } catch (Throwable ignored) {
        }
        try {
            org.telegram.ui.eve.premium.EvePremiumRepository.getInstance().onAccountChanged();
        } catch (Throwable ignored) {
        }

        if (isFirebaseGoogleMatchedForAccount(account)) {
            EveUserProfile adminProfile = resolveCachedProfileForAccount(account);
            if (adminProfile == null) {
                FirebaseUser fbUser = getCurrentUser();
                if (fbUser != null && !fbUser.isAnonymous()) {
                    adminProfile = buildLocalProfile(fbUser, null);
                    saveCachedProfileForAccount(account, adminProfile);
                }
            }
            cachedProfile = adminProfile;
            currentSyncState = (adminProfile != null && adminProfile.syncedWithBackend && !adminProfile.eveId.isEmpty())
                    ? EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED
                    : EveAuthCoordinator.SyncState.SIGNED_IN;
            lastSyncDiagnostic = "";
            notifyListeners(true, adminProfile, currentSyncState, lastSyncDiagnostic);
            if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
                ensureStudentSessionSilently(account, null);
            }
            return;
        }

        // Switching to a student slot must NEVER clear Admin Account A's Firebase Google session,
        // Admin Portal unlock binding (already scoped by Admin email/uid), or public caches.
        try {
            org.telegram.ui.eve.admin.EveAdminRepository.getInstance().clearOnAccountSwitch();
        } catch (Throwable ignored) {
        }
        EveUserProfile studentProfile = resolveCachedProfileForAccount(account);
        cachedProfile = studentProfile;
        boolean hasStudentSession = studentProfile != null || getValidStudentTokenRecord(account, 0L) != null;
        currentSyncState = (studentProfile != null && studentProfile.syncedWithBackend && !studentProfile.eveId.isEmpty())
                ? EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED
                : EveAuthCoordinator.SyncState.SIGNED_IN;
        lastSyncDiagnostic = "";
        notifyListeners(hasStudentSession, studentProfile, currentSyncState, "");
        if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
            ensureStudentSessionSilently(account, null);
        }
    }

    public boolean isAuthenticated() {
        return isSessionMatchedForAccount(UserConfig.selectedAccount);
    }

    public boolean isSignedInAccount() {
        final int account = UserConfig.selectedAccount;
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return false;
        }
        if (!initialized) {
            ensureCachedProfileLoaded();
            EveUserProfile profile = resolveCachedProfileForAccount(account);
            if (profile != null && profile.uid != null && !profile.uid.isEmpty()) {
                if ("telegram_student".equalsIgnoreCase(profile.authProvider)
                        || "anonymous".equalsIgnoreCase(profile.authProvider)) {
                    return true;
                }
                String boundEmail = tg.getBoundEmailForAccount(account);
                String cachedEmail = EveTelegramSessionManager.normalizeEmail(profile.email);
                return boundEmail != null && cachedEmail != null && boundEmail.equals(cachedEmail);
            }
            return getValidStudentTokenRecord(account, 0L) != null;
        }
        return isFirebaseGoogleMatchedForAccount(account) || getValidStudentTokenRecord(account, 0L) != null
                || resolveCachedProfileForAccount(account) != null;
    }

    public void verifyCurrentAdminSessionWithServer(@NonNull AdminSessionVerifyCallback callback) {
        ensureInitialized();
        final int account = UserConfig.selectedAccount;
        if (!isFirebaseGoogleMatchedForAccount(account)) {
            mainHandler.post(() -> callback.onRevoked("Admin Google session is no longer active."));
            return;
        }
        FirebaseUser fbUser = getCurrentUser();
        if (fbUser == null) {
            mainHandler.post(() -> callback.onRevoked("Admin Google session expired."));
            return;
        }
        fbUser.getIdToken(false)
                .addOnSuccessListener(tokenResult -> {
                    String idToken = tokenResult != null ? tokenResult.getToken() : null;
                    if (TextUtils.isEmpty(idToken)) {
                        mainHandler.post(() -> callback.onRevoked("Missing admin ID token."));
                        return;
                    }
                    ioExecutor.execute(() -> {
                        try {
                            EveBackendClient.AuthMeResponse me = backendClient.fetchAuthMe(idToken);
                            if (me != null && me.isAdmin && me.emailVerified && !TextUtils.isEmpty(me.email)) {
                                mainHandler.post(() -> callback.onVerified(me));
                            } else {
                                mainHandler.post(() -> callback.onRevoked("Admin permissions have been revoked."));
                            }
                        } catch (EveBackendClient.BackendException be) {
                            String msg = !TextUtils.isEmpty(be.getMessage()) ? be.getMessage() : "Admin verification failed.";
                            if (be.httpStatus == 401 || be.httpStatus == 403 || be.unauthorized || be.accountDisabled) {
                                mainHandler.post(() -> callback.onRevoked(msg));
                            } else {
                                mainHandler.post(() -> callback.onTransientError(msg));
                            }
                        } catch (Throwable t) {
                            String msg = t.getMessage() != null ? t.getMessage() : "Unable to verify admin session.";
                            mainHandler.post(() -> callback.onTransientError(msg));
                        }
                    });
                })
                .addOnFailureListener(e -> {
                    if (isDisabledError(e)) {
                        mainHandler.post(() -> callback.onRevoked("This admin account is disabled."));
                    } else {
                        String msg = e != null && e.getMessage() != null ? e.getMessage() : "Token verification failed.";
                        mainHandler.post(() -> callback.onTransientError(msg));
                    }
                });
    }

    public void refreshSessionSilentlyIfSignedIn() {
        if (!initialized) {
            ioExecutor.execute(() -> {
                ensureInitialized();
                if (isSignedInAccount()) {
                    mainHandler.post(this::refreshSessionSilentlyIfSignedIn);
                }
            });
            return;
        }
        if (!isSignedInAccount()) {
            return;
        }
        reloadUserAndSync(new AuthCallback() {
            @Override
            public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                org.telegram.ui.eve.notifications.EveNotificationHelper.syncFcmTokenIfSignedIn();
            }

            @Override
            public void onError(@NonNull String message, boolean accountDisabled) {
            }
        });
    }

    @Nullable
    public EveUserProfile getCachedProfile() {
        final int account = UserConfig.selectedAccount;
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return null;
        }
        if (!initialized) {
            ensureCachedProfileLoaded();
            if (!isSignedInAccount()) {
                return null;
            }
            EveUserProfile scoped = resolveCachedProfileForAccount(account);
            cachedProfile = scoped;
            return scoped;
        }
        if (isFirebaseGoogleMatchedForAccount(account)) {
            FirebaseUser user = getCurrentUser();
            EveUserProfile local = resolveCachedProfileForAccount(account);
            if (local == null || (user != null && !user.getUid().equals(profileUid(local)))) {
                local = buildLocalProfile(user, null);
                saveCachedProfileForAccount(account, local);
            } else {
                cachedProfile = local;
            }
            return local;
        }
        EveUserProfile studentLocal = resolveCachedProfileForAccount(account);
        if (studentLocal != null
                && !"telegram_student".equalsIgnoreCase(studentLocal.authProvider)
                && !"anonymous".equalsIgnoreCase(studentLocal.authProvider)) {
            // Never expose another account's Google/Admin profile on a non-matched student slot.
            studentLocal = null;
        }
        if (studentLocal == null && getValidStudentTokenRecord(account, 0L) != null) {
            studentLocal = buildTelegramStudentLocalProfile(account, null);
            saveCachedProfileForAccount(account, studentLocal);
        }
        cachedProfile = studentLocal;
        return studentLocal;
    }

    @NonNull
    public String getActiveUidSync() {
        return getUidForAccountSync(UserConfig.selectedAccount);
    }

    @NonNull
    public String getUidForAccountSync(int account) {
        if (account == UserConfig.selectedAccount) {
            EveUserProfile p = getCachedProfile();
            if (p != null && p.uid != null && !p.uid.trim().isEmpty()) {
                return p.uid.trim();
            }
        } else {
            EveUserProfile scoped = resolveCachedProfileForAccount(account);
            if (scoped != null && scoped.uid != null && !scoped.uid.trim().isEmpty()) {
                return scoped.uid.trim();
            }
        }
        if (isFirebaseGoogleMatchedForAccount(account)) {
            FirebaseUser fb = getCurrentUser();
            if (fb != null && fb.getUid() != null) {
                return fb.getUid();
            }
        }
        String tgUid = EveTelegramSessionManager.getInstance().getLinkedTelegramUserId(account);
        if (tgUid != null && !tgUid.trim().isEmpty() && getValidStudentTokenRecord(account, 0L) != null) {
            return "tg:" + tgUid.trim();
        }
        return "";
    }

    @Nullable
    public String getCachedStudentTokenSync(int account) {
        StudentTokenRecord rec = getValidStudentTokenRecord(account, STUDENT_JWT_REFRESH_MARGIN_MS);
        return rec != null && !rec.token.isEmpty() ? rec.token : null;
    }

    private static String profileUid(@Nullable EveUserProfile profile) {
        return profile != null && profile.uid != null ? profile.uid : "";
    }

    public void addSessionListener(@NonNull SessionListener listener) {
        listeners.addIfAbsent(listener);
    }

    public void removeSessionListener(@NonNull SessionListener listener) {
        listeners.remove(listener);
    }

    private void notifyListeners(
            boolean authenticated,
            @Nullable EveUserProfile profile,
            @NonNull EveAuthCoordinator.SyncState state,
            @NonNull String diagnostic) {
        mainHandler.post(() -> {
            for (SessionListener listener : listeners) {
                listener.onSessionChanged(authenticated, profile, state, diagnostic);
            }
        });
    }

    public void signInWithEmail(@NonNull String email, @NonNull String password, @NonNull AuthCallback callback) {
        ensureInitialized();
        EveAuthValidator.ValidationResult validation = EveAuthValidator.validateLoginInput(email, password);
        if (!validation.valid) {
            postError(callback, validation.errorMessage, false);
            return;
        }
        if (firebaseAuth == null) {
            postError(callback, "Authentication service is unavailable.", false);
            return;
        }
        final String cleanEmail = EveAuthValidator.normalizeEmail(email);
        firebaseAuth.signInWithEmailAndPassword(cleanEmail, password)
                .addOnSuccessListener(authResult -> {
                    FirebaseUser user = authResult.getUser();
                    if (user == null) {
                        postError(callback, "Sign-in succeeded but user session could not be loaded.", false);
                        return;
                    }
                    // If the user previously attempted Google Sign-In for this email, link Google securely now.
                    AuthCredential linkCred = pendingLinkCredential;
                    if (linkCred != null) {
                        pendingLinkCredential = null;
                        pendingLinkEmail = null;
                        user.linkWithCredential(linkCred)
                                .addOnCompleteListener(linkTask -> {
                                    if (!linkTask.isSuccessful()) {
                                        FileLog.e("EveAuthManager: Google credential link skipped/failed", linkTask.getException());
                                    }
                                    completeLocalLoginAndStartSync(user, null, callback);
                                });
                    } else {
                        completeLocalLoginAndStartSync(user, null, callback);
                    }
                })
                .addOnFailureListener(e -> postError(callback, mapFirebaseError(e), isDisabledError(e)));
    }

    public void registerWithEmail(
            @NonNull String fullName,
            @NonNull String email,
            @NonNull String password,
            @NonNull String confirmPassword,
            @NonNull AuthCallback callback) {
        ensureInitialized();
        EveAuthValidator.ValidationResult validation = EveAuthValidator.validateRegistrationInput(
                fullName, email, password, confirmPassword);
        if (!validation.valid) {
            postError(callback, validation.errorMessage, false);
            return;
        }
        if (firebaseAuth == null) {
            postError(callback, "Authentication service is unavailable.", false);
            return;
        }
        final String trimmedName = fullName.trim();
        final String cleanEmail = EveAuthValidator.normalizeEmail(email);

        firebaseAuth.createUserWithEmailAndPassword(cleanEmail, password)
                .addOnSuccessListener(authResult -> {
                    FirebaseUser user = authResult.getUser();
                    if (user == null) {
                        postError(callback, "Account created but user session could not be loaded.", false);
                        return;
                    }
                    UserProfileChangeRequest profileUpdate = new UserProfileChangeRequest.Builder()
                            .setDisplayName(trimmedName)
                            .build();
                    user.updateProfile(profileUpdate).addOnCompleteListener(updateTask -> {
                        user.sendEmailVerification().addOnFailureListener(err ->
                                FileLog.e("EveAuthManager: sendEmailVerification failed", err));
                        completeLocalLoginAndStartSync(user, trimmedName, callback);
                    });
                })
                .addOnFailureListener(e -> postError(callback, mapFirebaseError(e), isDisabledError(e)));
    }

    private void completeLocalLoginAndStartSync(
            @NonNull FirebaseUser user,
            @Nullable String overrideDisplayName,
            @NonNull AuthCallback callback) {
        org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        if (!user.isAnonymous() && user.getEmail() != null && !user.getEmail().trim().isEmpty()) {
            EveTelegramSessionManager.getInstance().bindEmailToAccountIfReal(UserConfig.selectedAccount, user.getEmail());
        }
        EveUserProfile localProfile = buildLocalProfile(user, overrideDisplayName);
        saveCachedProfile(localProfile);
        currentSyncState = EveAuthCoordinator.SyncState.SYNCING;
        lastSyncDiagnostic = "Synchronizing profile with EVE Cloud...";
        notifyListeners(true, localProfile, currentSyncState, lastSyncDiagnostic);
        syncSessionWithBackend(user, overrideDisplayName, callback);
    }

    public void ensureStudentSessionSilently(int account, @Nullable AuthCallback callback) {
        ioExecutor.execute(() -> {
            EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
            if (!tg.isRealMtprotoSession(account)) {
                if (callback != null) {
                    postError(callback, "Active Telegram session required.", false);
                }
                return;
            }
            ensureInitialized();
            String tgUserId = tg.getLinkedTelegramUserId(account);
            String tgDisplayName = tg.getLinkedTelegramDisplayName(account);
            String tgUsername = tg.getLinkedTelegramUsername(account);
            String tgPhone = tg.getLinkedTelegramPhone(account);
            String tgBio = tg.getLinkedTelegramBio(account);
            if (tgUserId == null || tgUserId.trim().isEmpty()) {
                if (callback != null) {
                    postError(callback, "Active Telegram user ID is unavailable.", false);
                }
                return;
            }

            // If this Telegram account explicitly holds a verified Admin Google Firebase session,
            // keep that Admin session intact. Never touch Firebase Google sessions belonging to other accounts.
            if (isFirebaseGoogleMatchedForAccount(account)) {
                EveUserProfile existingAdmin = resolveCachedProfileForAccount(account);
                if (org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(existingAdmin)) {
                    if (callback != null) {
                        postSuccess(callback, existingAdmin, new EveAuthCoordinator.SyncOutcome(
                                currentSyncState, existingAdmin, 200, "/api/users/sync", "OK",
                                "Admin session active.", false, false));
                    }
                    return;
                }
                // Only clear Firebase session if a non-admin Google user is bound to THIS account.
                org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
                tg.clearBoundEmailForAccount(account);
                if (firebaseAuth != null) {
                    try {
                        firebaseAuth.signOut();
                    } catch (Throwable ignored) {
                    }
                }
            }

            final String capturedScope = resolveAccountScopeKey(account);
            final long capturedGeneration = getAccountGeneration(account);
            final String capturedTgUserId = tgUserId.trim();
            final String expectedUid = "tg:" + capturedTgUserId;
            Object lock = studentSessionLocks.computeIfAbsent(capturedScope, k -> new Object());
            synchronized (lock) {
                if (capturedGeneration != getAccountGeneration(account)
                        || !capturedScope.equals(resolveAccountScopeKey(account))
                        || !capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)))) {
                    if (callback != null) {
                        postError(callback, "Account changed during session sync.", false);
                    }
                    return;
                }
                String signature = account + "|" + capturedTgUserId
                        + "|" + (tgDisplayName != null ? tgDisplayName : "")
                        + "|" + (tgUsername != null ? tgUsername : "");

                StudentTokenRecord tokenRec = getValidStudentTokenRecordForIdentity(
                        account, capturedScope, capturedTgUserId, STUDENT_JWT_REFRESH_MARGIN_MS);
                EveUserProfile existingProfile = resolveCachedProfileForAccount(account);
                if (tokenRec != null
                        && signature.equals(lastSyncedStudentSignature)
                        && existingProfile != null
                        && expectedUid.equals(existingProfile.uid)
                        && !existingProfile.eveId.isEmpty()
                        && existingProfile.syncedWithBackend) {
                    if (account == UserConfig.selectedAccount
                            && capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))) {
                        cachedProfile = existingProfile;
                        currentSyncState = EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED;
                    }
                    if (callback != null) {
                        postSuccess(callback, existingProfile, new EveAuthCoordinator.SyncOutcome(
                                EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, existingProfile, 200,
                                "/api/users/sync", "OK", "Profile already synchronized.", false, false));
                    }
                    return;
                }

                try {
                    String existingCat = existingProfile != null && expectedUid.equals(existingProfile.uid)
                            && !TextUtils.isEmpty(existingProfile.category)
                            ? existingProfile.category : null;
                    Boolean existingPwd = existingProfile != null && expectedUid.equals(existingProfile.uid)
                            ? existingProfile.pwd : null;
                    String existingPhoto = existingProfile != null && expectedUid.equals(existingProfile.uid)
                            && EveUserProfile.isSafePhotoUrl(existingProfile.photoUrl)
                            ? existingProfile.photoUrl : null;
                    String clientVer = getClientAppVersion();
                    if (tokenRec == null) {
                        EveBackendClient.StudentSessionResponse sessionResp =
                                fetchVerifiedStudentSession(
                                        account, capturedScope, capturedTgUserId,
                                        tgDisplayName, tgUsername,
                                        tgPhone, existingPhoto, existingCat, existingPwd, clientVer, false);
                        String respUid = sessionResp.uid != null ? sessionResp.uid.trim() : "";
                        if (!expectedUid.equals(respUid)
                                || !saveStudentTokenRecordForIdentity(
                                        account, capturedScope, capturedTgUserId, capturedGeneration, sessionResp)) {
                            if (callback != null) {
                                postError(callback, "Account changed or identity mismatch during session sync.", false);
                            }
                            return;
                        }
                        tokenRec = getValidStudentTokenRecordForIdentity(account, capturedScope, capturedTgUserId, 0L);
                    }
                    if (tokenRec == null || tokenRec.token.isEmpty()) {
                        if (capturedGeneration == getAccountGeneration(account)
                                && capturedScope.equals(resolveAccountScopeKey(account))) {
                            lastSyncedStudentSignature = "";
                        }
                        if (callback != null) {
                            postError(callback, "Could not establish student session.", false);
                        }
                        return;
                    }

                    EveUserProfile workingProfile = buildTelegramStudentLocalProfile(account, tgDisplayName);
                    if (existingProfile != null && expectedUid.equals(existingProfile.uid) && !existingProfile.eveId.isEmpty()) {
                        workingProfile = workingProfile.withBackendSync(
                                existingProfile.eveId,
                                workingProfile.displayName,
                                existingProfile.username,
                                existingProfile.category,
                                existingProfile.bio,
                                existingProfile.dob,
                                existingProfile.phone,
                                false,
                                workingProfile.updatedAt
                        );
                    }
                    if (!saveCachedProfileForIdentity(account, capturedScope, capturedGeneration, expectedUid, workingProfile)) {
                        if (callback != null) {
                            postError(callback, "Account changed during session sync.", false);
                        }
                        return;
                    }

                    EveAuthCoordinator.SyncOutcome outcome = EveAuthCoordinator.executeCloudSync(
                            backendClient, workingProfile, tokenRec.token,
                            capturedTgUserId, tgUsername, tgPhone, tgDisplayName, tgBio);

                    if (outcome.state == EveAuthCoordinator.SyncState.AUTH_EXPIRED) {
                        if (capturedGeneration != getAccountGeneration(account)
                                || !capturedScope.equals(resolveAccountScopeKey(account))) {
                            if (callback != null) {
                                postError(callback, "Account changed during session refresh.", false);
                            }
                            return;
                        }
                        EveBackendClient.StudentSessionResponse refreshed =
                                fetchVerifiedStudentSession(
                                        account, capturedScope, capturedTgUserId,
                                        tgDisplayName, tgUsername,
                                        tgPhone, existingPhoto, existingCat, existingPwd, clientVer, true);
                        String refreshedUid = refreshed.uid != null ? refreshed.uid.trim() : "";
                        if (!expectedUid.equals(refreshedUid)
                                || !saveStudentTokenRecordForIdentity(
                                        account, capturedScope, capturedTgUserId, capturedGeneration, refreshed)) {
                            if (callback != null) {
                                postError(callback, "Account changed or identity mismatch during session refresh.", false);
                            }
                            return;
                        }
                        tokenRec = getValidStudentTokenRecordForIdentity(account, capturedScope, capturedTgUserId, 0L);
                        outcome = EveAuthCoordinator.executeCloudSync(
                                backendClient, workingProfile, refreshed.token,
                                capturedTgUserId, tgUsername, tgPhone, tgDisplayName, tgBio);
                    }

                    boolean stillCurrent = capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))
                            && capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)));
                    if (!stillCurrent) {
                        if (callback != null) {
                            postError(callback, "Account changed before applying profile sync result.", false);
                        }
                        return;
                    }

                    if (outcome.state == EveAuthCoordinator.SyncState.ACCOUNT_DISABLED) {
                        clearStudentSessionForAccount(account);
                        lastSyncedStudentSignature = "";
                        if (account == UserConfig.selectedAccount) {
                            currentSyncState = EveAuthCoordinator.SyncState.ACCOUNT_DISABLED;
                            lastSyncDiagnostic = outcome.message;
                            notifyListeners(false, null, currentSyncState, lastSyncDiagnostic);
                        }
                        if (callback != null) {
                            postError(callback, outcome.message, true);
                        }
                        return;
                    }

                    if (outcome.profile != null) {
                        boolean savedProfile = saveCachedProfileForIdentity(
                                account, capturedScope, capturedGeneration, expectedUid, outcome.profile);
                        if (!savedProfile) {
                            if (callback != null) {
                                postError(callback, "Profile owner mismatch or account changed.", false);
                            }
                            return;
                        }
                        if (outcome.state == EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED) {
                            lastSyncedStudentSignature = signature;
                            if (tokenRec != null && !TextUtils.isEmpty(tokenRec.token)) {
                                EveUserProfile withAvatar = uploadTelegramProfileAvatarIfNeeded(account, tokenRec.token, outcome.profile);
                                if (withAvatar != null) {
                                    saveCachedProfileForIdentity(
                                            account, capturedScope, capturedGeneration, expectedUid, withAvatar);
                                    outcome = new EveAuthCoordinator.SyncOutcome(
                                            outcome.state, withAvatar, outcome.httpStatus, outcome.endpoint,
                                            outcome.errorCode, outcome.message, outcome.shouldQueueOfflineRetry, outcome.shouldSignOut);
                                }
                            }
                            if (capturedGeneration == getAccountGeneration(account)
                                    && capturedScope.equals(resolveAccountScopeKey(account))) {
                                EvePresenceManager.getInstance().triggerPresenceIfForeground();
                            }
                        }
                    }

                    if (account == UserConfig.selectedAccount
                            && capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))) {
                        currentSyncState = outcome.state;
                        lastSyncDiagnostic = outcome.message;
                        notifyListeners(true, outcome.profile != null ? outcome.profile : workingProfile,
                                outcome.state, outcome.message);
                    }
                    if (callback != null) {
                        EveUserProfile delivered = outcome.profile != null ? outcome.profile : workingProfile;
                        postSuccess(callback, delivered, outcome);
                    } else if (outcome.state == EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED
                            && capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))) {
                        org.telegram.ui.eve.notifications.EveNotificationHelper.syncFcmTokenIfSignedIn();
                    }
                } catch (EveBackendClient.BackendException be) {
                    boolean stillCurrent = capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))
                            && capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)));
                    boolean disabled = be.kind == EveBackendClient.ErrorKind.ACCOUNT_DISABLED || be.httpStatus == 403;
                    if (stillCurrent) {
                        lastSyncedStudentSignature = "";
                        if (disabled) {
                            clearStudentSessionForAccount(account);
                        }
                    }
                    String errMsg = !TextUtils.isEmpty(be.getMessage())
                            ? be.getMessage()
                            : "Unable to connect student session. Please retry.";
                    if (callback != null) {
                        postError(callback, errMsg, stillCurrent && disabled);
                    }
                } catch (Throwable t) {
                    if (capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))) {
                        lastSyncedStudentSignature = "";
                    }
                    FileLog.e("EveAuthManager: silent student session failed", t);
                    if (callback != null) {
                        postError(callback, "Unable to connect student session. Please retry.", false);
                    }
                }
            }
        });
    }

    public void ensureStudentToken(int account, boolean forceRefresh, @NonNull TokenCallback callback) {
        ioExecutor.execute(() -> {
            EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
            if (!tg.isRealMtprotoSession(account)) {
                mainHandler.post(() -> callback.onToken(null, "Active Telegram session required."));
                return;
            }
            ensureInitialized();
            final long capturedGeneration = getAccountGeneration(account);
            final String capturedScope = resolveAccountScopeKey(account);
            if (isFirebaseGoogleMatchedForAccount(account)) {
                FirebaseUser user = getCurrentUser();
                if (user != null) {
                    final String capturedFirebaseUid = user.getUid();
                    user.getIdToken(forceRefresh)
                            .addOnSuccessListener(result -> {
                                String tok = result != null ? result.getToken() : null;
                                FirebaseUser current = getCurrentUser();
                                if (capturedGeneration != getAccountGeneration(account)
                                        || !capturedScope.equals(resolveAccountScopeKey(account))
                                        || current == null
                                        || !capturedFirebaseUid.equals(current.getUid())) {
                                    mainHandler.post(() -> callback.onToken(null, "Account changed during authentication."));
                                    return;
                                }
                                if (tok == null || tok.trim().isEmpty()) {
                                    mainHandler.post(() -> callback.onToken(null, "Authentication token unavailable."));
                                } else {
                                    mainHandler.post(() -> callback.onToken(tok, null));
                                }
                            })
                            .addOnFailureListener(e -> mainHandler.post(() -> callback.onToken(null, mapFirebaseError(e))));
                    return;
                }
            }

            String rawTgUserId = tg.getLinkedTelegramUserId(account);
            if (rawTgUserId == null || rawTgUserId.trim().isEmpty()) {
                mainHandler.post(() -> callback.onToken(null, "Active Telegram user ID is unavailable."));
                return;
            }
            final String capturedTgUserId = rawTgUserId.trim();
            final String expectedUid = "tg:" + capturedTgUserId;

            if (!forceRefresh) {
                StudentTokenRecord cachedToken = getValidStudentTokenRecordForIdentity(
                        account, capturedScope, capturedTgUserId, STUDENT_JWT_REFRESH_MARGIN_MS);
                if (cachedToken != null && !cachedToken.token.isEmpty()) {
                    mainHandler.post(() -> callback.onToken(cachedToken.token, null));
                    return;
                }
            }

            Object lock = studentSessionLocks.computeIfAbsent(capturedScope, k -> new Object());
            synchronized (lock) {
                if (capturedGeneration != getAccountGeneration(account)
                        || !capturedScope.equals(resolveAccountScopeKey(account))
                        || !capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)))) {
                    mainHandler.post(() -> callback.onToken(null, "Account changed during authentication."));
                    return;
                }
                if (!forceRefresh) {
                    StudentTokenRecord cachedAfterWait = getValidStudentTokenRecordForIdentity(
                            account, capturedScope, capturedTgUserId, STUDENT_JWT_REFRESH_MARGIN_MS);
                    if (cachedAfterWait != null && !cachedAfterWait.token.isEmpty()) {
                        mainHandler.post(() -> callback.onToken(cachedAfterWait.token, null));
                        return;
                    }
                }
                try {
                    EveBackendClient.StudentSessionResponse resp = fetchVerifiedStudentSession(
                            account, capturedScope, capturedTgUserId,
                            tg.getLinkedTelegramDisplayName(account),
                            tg.getLinkedTelegramUsername(account),
                            tg.getLinkedTelegramPhone(account),
                            null, null, null, getClientAppVersion(), forceRefresh);
                    String respUid = resp.uid != null ? resp.uid.trim() : "";
                    if (!expectedUid.equals(respUid)) {
                        mainHandler.post(() -> callback.onToken(null, "Authentication identity mismatch."));
                        return;
                    }
                    if (!saveStudentTokenRecordForIdentity(
                            account, capturedScope, capturedTgUserId, capturedGeneration, resp)) {
                        mainHandler.post(() -> callback.onToken(null, "Account changed during authentication."));
                        return;
                    }
                    mainHandler.post(() -> callback.onToken(resp.token, null));
                } catch (EveBackendClient.BackendException be) {
                    if ((be.kind == EveBackendClient.ErrorKind.ACCOUNT_DISABLED || be.httpStatus == 403)
                            && capturedGeneration == getAccountGeneration(account)
                            && capturedScope.equals(resolveAccountScopeKey(account))
                            && capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)))) {
                        clearStudentSessionForAccount(account);
                    }
                    String err = !TextUtils.isEmpty(be.getMessage()) ? be.getMessage() : "Student session unavailable.";
                    mainHandler.post(() -> callback.onToken(null, err));
                } catch (Throwable t) {
                    mainHandler.post(() -> callback.onToken(null, "Student session unavailable."));
                }
            }
        });
    }

    @NonNull
    private static String safeTrim(@Nullable String value) {
        return value != null ? value.trim() : "";
    }

    public void sendPasswordReset(@NonNull String email, @NonNull SimpleCallback callback) {
        ensureInitialized();
        EveAuthValidator.ValidationResult validation = EveAuthValidator.validateEmail(email);
        if (!validation.valid) {
            mainHandler.post(() -> callback.onError(validation.errorMessage));
            return;
        }
        if (firebaseAuth == null) {
            mainHandler.post(() -> callback.onError("Authentication service is unavailable."));
            return;
        }
        String cleanEmail = EveAuthValidator.normalizeEmail(email);
        firebaseAuth.sendPasswordResetEmail(cleanEmail)
                .addOnSuccessListener(unused -> mainHandler.post(() ->
                        callback.onSuccess("Password reset instructions have been sent to " + cleanEmail + ".")))
                .addOnFailureListener(e -> mainHandler.post(() -> callback.onError(mapFirebaseError(e))));
    }

    public void sendEmailVerification(@NonNull SimpleCallback callback) {
        FirebaseUser user = getCurrentUser();
        if (user == null) {
            mainHandler.post(() -> callback.onError("Please sign in first."));
            return;
        }
        if (user.isEmailVerified()) {
            mainHandler.post(() -> callback.onSuccess("Your email address is already verified."));
            return;
        }
        user.sendEmailVerification()
                .addOnSuccessListener(unused -> mainHandler.post(() ->
                        callback.onSuccess("Verification email sent to " + (user.getEmail() != null ? user.getEmail() : "your email") + ".")))
                .addOnFailureListener(e -> mainHandler.post(() -> callback.onError(mapFirebaseError(e))));
    }

    public void reloadUserAndSync(@NonNull AuthCallback callback) {
        final int account = UserConfig.selectedAccount;
        FirebaseUser user = getCurrentUser();
        if (user == null || !isFirebaseGoogleMatchedForAccount(account)) {
            ensureStudentSessionSilently(account, callback);
            return;
        }
        if (!syncInFlight.compareAndSet(false, true)) {
            EveUserProfile local = getCachedProfile();
            if (local != null) {
                postSuccess(callback, local, new EveAuthCoordinator.SyncOutcome(
                        EveAuthCoordinator.SyncState.SYNCING, local, 0, "/api/users/sync", "IN_FLIGHT",
                        "Profile sync already in progress...", false, false));
            }
            return;
        }
        currentSyncState = EveAuthCoordinator.SyncState.SYNCING;
        lastSyncDiagnostic = "Refreshing session and synchronizing with EVE Cloud...";
        notifyListeners(true, getCachedProfile(), currentSyncState, lastSyncDiagnostic);

        user.reload()
                .addOnSuccessListener(unused -> {
                    FirebaseUser refreshed = getCurrentUser();
                    if (refreshed == null) {
                        syncInFlight.set(false);
                        currentSyncState = EveAuthCoordinator.SyncState.AUTH_EXPIRED;
                        postError(callback, "Session is no longer valid. Please sign in again.", false);
                        return;
                    }
                    runFreshTokenSync(refreshed, null, true, callback);
                })
                .addOnFailureListener(e -> {
                    if (isDisabledError(e)) {
                        syncInFlight.set(false);
                        signOut(ApplicationLoader.applicationContext, () ->
                                postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_USER_DISABLED", null), true));
                    } else {
                        // Even if user.reload() fails due to transient network, try fresh token sync or report offline clearly.
                        runFreshTokenSync(user, null, true, callback);
                    }
                });
    }

    /**
     * Initiates Google Sign-In with an explicit Google Account Picker by calling
     * {@link GoogleSignInClient#signOut()} first so Android always shows the Gmail chooser.
     * Falls back to Android Credential Manager explicit picker only if Play Services Sign-In
     * fails to launch or return an ID token.
     */
    public void signInWithGoogle(@NonNull Activity activity, @NonNull AuthCallback callback) {
        ensureInitialized();
        if (firebaseAuth == null) {
            postError(callback, "Authentication service is unavailable.", false);
            return;
        }
        String webClientId = resolveDefaultWebClientId(activity);
        if (!EveAuthValidator.isValidWebOAuthClientId(webClientId)) {
            postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_MISSING_WEB_CLIENT_ID", null), false);
            return;
        }
        pendingLinkCredential = null;
        pendingLinkEmail = null;

        try {
            GoogleSignInOptions gso = new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                    .requestIdToken(webClientId)
                    .requestEmail()
                    .build();
            GoogleSignInClient googleClient = GoogleSignIn.getClient(activity, gso);
            googleClient.signOut().addOnCompleteListener(activity, signOutTask -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (activeGoogleResultObserver != null) {
                    NotificationCenter.getGlobalInstance().removeObserver(activeGoogleResultObserver, NotificationCenter.onActivityResultReceived);
                    activeGoogleResultObserver = null;
                }
                NotificationCenter.NotificationCenterDelegate resultObserver = new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        if (args == null || args.length < 3 || !(args[0] instanceof Integer)) {
                            return;
                        }
                        int requestCode = (Integer) args[0];
                        if (requestCode != BasePermissionsActivity.REQUEST_CODE_EVE_GOOGLE_SIGN_IN) {
                            return;
                        }
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);
                        if (activeGoogleResultObserver == this) {
                            activeGoogleResultObserver = null;
                        }
                        int resultCode = args[1] instanceof Integer ? (Integer) args[1] : Activity.RESULT_CANCELED;
                        Intent data = args[2] instanceof Intent ? (Intent) args[2] : null;
                        handleLegacyGooglePickerResult(activity, webClientId, resultCode, data, callback);
                    }
                };
                activeGoogleResultObserver = resultObserver;
                NotificationCenter.getGlobalInstance().addObserver(resultObserver, NotificationCenter.onActivityResultReceived);
                try {
                    activity.startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_EVE_GOOGLE_SIGN_IN);
                } catch (Throwable launchErr) {
                    NotificationCenter.getGlobalInstance().removeObserver(resultObserver, NotificationCenter.onActivityResultReceived);
                    if (activeGoogleResultObserver == resultObserver) {
                        activeGoogleResultObserver = null;
                    }
                    FileLog.e("EveAuthManager: GoogleSignInClient intent launch failed; falling back to Credential Manager picker", launchErr);
                    launchGoogleCredentialStage(
                            activity,
                            webClientId,
                            EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER,
                            callback);
                }
            });
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: GoogleSignInClient setup failed; falling back to Credential Manager picker", t);
            launchGoogleCredentialStage(
                    activity,
                    webClientId,
                    EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER,
                    callback);
        }
    }

    private void handleLegacyGooglePickerResult(
            @NonNull Activity activity,
            @NonNull String webClientId,
            int resultCode,
            @Nullable Intent data,
            @NonNull AuthCallback callback) {
        if (data == null && resultCode == Activity.RESULT_CANCELED) {
            postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_CREDENTIAL_CANCELLED", null), false);
            return;
        }
        try {
            GoogleSignInAccount account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
            String idToken = account != null ? account.getIdToken() : null;
            if (TextUtils.isEmpty(idToken)) {
                FileLog.e("EveAuthManager: GoogleSignIn returned empty ID token; falling back to Credential Manager picker");
                launchGoogleCredentialStage(
                        activity,
                        webClientId,
                        EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER,
                        callback);
                return;
            }
            signInWithGoogleIdToken(idToken, account.getDisplayName(), account.getEmail(), callback);
        } catch (ApiException e) {
            int code = e.getStatusCode();
            if (code == GoogleSignInStatusCodes.SIGN_IN_CANCELLED || code == CommonStatusCodes.CANCELED) {
                postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_CREDENTIAL_CANCELLED", null), false);
                return;
            }
            if (code == CommonStatusCodes.NETWORK_ERROR) {
                postError(callback, "Network error while signing in with Google. Please try again.", false);
                return;
            }
            FileLog.e("EveAuthManager: GoogleSignInApi failed with status " + code + "; trying Credential Manager picker", e);
            launchGoogleCredentialStage(
                    activity,
                    webClientId,
                    EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER,
                    callback);
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: GoogleSignIn result handling failed", t);
            postError(callback, "Failed to verify Google account credential. Please try again.", false);
        }
    }

    private void launchGoogleCredentialStage(
            @NonNull Activity activity,
            @NonNull String webClientId,
            @NonNull EveAuthCoordinator.GoogleSignInStage stage,
            @NonNull AuthCallback callback) {
        CredentialManager credentialManager = CredentialManager.create(activity);
        GetCredentialRequest.Builder reqBuilder = new GetCredentialRequest.Builder();

        if (stage == EveAuthCoordinator.GoogleSignInStage.AUTHORIZED_ACCOUNTS_ONLY) {
            GetGoogleIdOption option = new GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(true)
                    .setServerClientId(webClientId)
                    .setAutoSelectEnabled(false)
                    .build();
            reqBuilder.addCredentialOption(option);
        } else if (stage == EveAuthCoordinator.GoogleSignInStage.ALL_DEVICE_ACCOUNTS_ONE_TAP) {
            GetGoogleIdOption option = new GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(webClientId)
                    .setAutoSelectEnabled(false)
                    .build();
            reqBuilder.addCredentialOption(option);
        } else {
            GetSignInWithGoogleOption option = new GetSignInWithGoogleOption.Builder(webClientId)
                    .build();
            reqBuilder.addCredentialOption(option);
        }

        credentialManager.getCredentialAsync(
                activity,
                reqBuilder.build(),
                new CancellationSignal(),
                ioExecutor,
                new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                    @Override
                    public void onResult(GetCredentialResponse result) {
                        handleGoogleCredentialResponse(result, callback);
                    }

                    @Override
                    public void onError(@NonNull GetCredentialException e) {
                        if (e instanceof GetCredentialCancellationException) {
                            if (stage != EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER) {
                                FileLog.d("EveAuthManager: Stage " + stage + " cancelled/dismissed; continuing to explicit Google picker.");
                                mainHandler.post(() -> launchGoogleCredentialStage(
                                        activity,
                                        webClientId,
                                        EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER,
                                        callback));
                                return;
                            }
                            postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_CREDENTIAL_CANCELLED", null), false);
                            return;
                        }
                        if (e instanceof NoCredentialException
                                || stage != EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER) {
                            EveAuthCoordinator.GoogleSignInStage nextStage = EveAuthCoordinator.nextGoogleFallbackStage(stage);
                            if (nextStage != null) {
                                FileLog.d("EveAuthManager: Credential Manager stage " + stage + " failed (" + e.getClass().getSimpleName() + "); retrying with " + nextStage);
                                mainHandler.post(() -> launchGoogleCredentialStage(activity, webClientId, nextStage, callback));
                                return;
                            }
                            if (e instanceof NoCredentialException) {
                                FileLog.e("EveAuthManager: All Google Sign-In Credential Manager stages exhausted", e);
                                postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_NO_GOOGLE_CREDENTIAL", e.getMessage()), false);
                                return;
                            }
                        }
                        FileLog.e("EveAuthManager: Credential Manager error at stage " + stage, e);
                        postError(callback, EveAuthValidator.mapAuthErrorMessage(null, e.getMessage()), false);
                    }
                }
        );
    }

    private void signInWithGoogleIdToken(
            @NonNull String idToken,
            @Nullable String displayName,
            @Nullable String emailHint,
            @NonNull AuthCallback callback) {
        AuthCredential firebaseCredential = GoogleAuthProvider.getCredential(idToken, null);
        if (firebaseAuth == null) {
            postError(callback, "Authentication service is unavailable.", false);
            return;
        }
        firebaseAuth.signInWithCredential(firebaseCredential)
                .addOnSuccessListener(authResult -> {
                    FirebaseUser user = authResult.getUser();
                    if (user == null) {
                        postError(callback, "Google Sign-In completed but user session was empty.", false);
                        return;
                    }
                    completeLocalLoginAndStartSync(user, displayName, callback);
                })
                .addOnFailureListener(e -> {
                    if (e instanceof FirebaseAuthUserCollisionException) {
                        pendingLinkCredential = firebaseCredential;
                        pendingLinkEmail = emailHint;
                        postError(callback, EveAuthValidator.mapAuthErrorMessage(
                                "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL", e.getMessage()), false);
                    } else {
                        postError(callback, mapFirebaseError(e), isDisabledError(e));
                    }
                });
    }

    private void handleGoogleCredentialResponse(@NonNull GetCredentialResponse response, @NonNull AuthCallback callback) {
        Credential credential = response.getCredential();
        if (credential instanceof CustomCredential
                && GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL.equals(credential.getType())) {
            try {
                GoogleIdTokenCredential googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.getData());
                signInWithGoogleIdToken(
                        googleIdTokenCredential.getIdToken(),
                        googleIdTokenCredential.getDisplayName(),
                        googleIdTokenCredential.getId(),
                        callback);
            } catch (Throwable t) {
                FileLog.e("EveAuthManager: Failed to parse Google ID token credential", t);
                postError(callback, "Failed to verify Google account credential. Please try again.", false);
            }
        } else {
            postError(callback, "Unsupported credential type returned by Google Sign-In.", false);
        }
    }

    public void getFreshIdToken(boolean forceRefresh, @NonNull TokenCallback callback) {
        ensureStudentToken(UserConfig.selectedAccount, forceRefresh, callback);
    }

    public void syncSessionWithBackend(
            @NonNull FirebaseUser user,
            @Nullable String overrideDisplayName,
            @NonNull AuthCallback callback) {
        if (!isFirebaseGoogleMatchedForAccount(UserConfig.selectedAccount)) {
            postError(callback, "Active Telegram session is required.", false);
            return;
        }
        if (!syncInFlight.compareAndSet(false, true)) {
            EveUserProfile local = getCachedProfile();
            if (local != null) {
                postSuccess(callback, local, new EveAuthCoordinator.SyncOutcome(
                        EveAuthCoordinator.SyncState.SYNCING, local, 0, "/api/users/sync", "IN_FLIGHT",
                        "Profile sync already in progress...", false, false));
            }
            return;
        }
        runFreshTokenSync(user, overrideDisplayName, true, callback);
    }

    private void runFreshTokenSync(
            @NonNull FirebaseUser user,
            @Nullable String overrideDisplayName,
            boolean allowRetryOn401,
            @NonNull AuthCallback callback) {
        final int syncAccount = UserConfig.selectedAccount;
        if (!isFirebaseGoogleMatchedForAccount(syncAccount)) {
            syncInFlight.set(false);
            postError(callback, "Active Telegram session is required.", false);
            return;
        }
        final EveUserProfile baseProfile = buildLocalProfile(user, overrideDisplayName);
        // Preserve any previously confirmed eveId while syncing so we never regress UI state.
        final EveUserProfile existing = resolveCachedProfileForAccount(syncAccount);
        final EveUserProfile workingProfile = (existing != null && user.getUid().equals(existing.uid) && !existing.eveId.isEmpty())
                ? baseProfile.withBackendSync(
                existing.eveId,
                baseProfile.displayName,
                existing.username,
                existing.category,
                existing.bio,
                existing.dob,
                existing.phone,
                existing.isAdmin,
                baseProfile.updatedAt)
                : baseProfile;
        saveCachedProfileForAccount(syncAccount, workingProfile);

        // Use cached Firebase token (~1ms) first; only force-refresh on automatic 401 retry.
        user.getIdToken(!allowRetryOn401)
                .addOnSuccessListener(tokenResult -> {
                    String idToken = tokenResult.getToken();
                    if (idToken == null || idToken.trim().isEmpty()) {
                        syncInFlight.set(false);
                        EveAuthCoordinator.SyncOutcome outcome = new EveAuthCoordinator.SyncOutcome(
                                EveAuthCoordinator.SyncState.AUTH_EXPIRED, workingProfile, 401,
                                "/api/users/sync", "EMPTY_ID_TOKEN",
                                "Firebase returned an empty ID token. Please sign in again.", false, false);
                        applySyncOutcome(syncAccount, outcome, callback);
                        return;
                    }
                    ioExecutor.execute(() -> {
                        if (!isFirebaseGoogleMatchedForAccount(syncAccount)) {
                            syncInFlight.set(false);
                            postError(callback, "Active Telegram account changed before sync completed.", false);
                            return;
                        }
                        EveTelegramSessionManager tgSession = EveTelegramSessionManager.getInstance();
                        String tgDisplayName = tgSession.getLinkedTelegramDisplayName(syncAccount);
                        String tgBio = tgSession.getLinkedTelegramBio(syncAccount);
                        EveAuthCoordinator.SyncOutcome outcome = EveAuthCoordinator.executeCloudSync(
                                backendClient, workingProfile, idToken,
                                null, null, null, tgDisplayName, tgBio);
                        if (outcome.state == EveAuthCoordinator.SyncState.AUTH_EXPIRED && allowRetryOn401) {
                            // One retry with another forced refresh in case of clock skew / key rotation.
                            runFreshTokenSync(user, overrideDisplayName, false, callback);
                            return;
                        }
                        syncInFlight.set(false);
                        applySyncOutcome(syncAccount, outcome, callback);
                    });
                })
                .addOnFailureListener(e -> {
                    syncInFlight.set(false);
                    if (isDisabledError(e)) {
                        signOut(ApplicationLoader.applicationContext, () ->
                                postError(callback, EveAuthValidator.mapAuthErrorMessage("ERROR_USER_DISABLED", null), true));
                        return;
                    }
                    String errCode = (e instanceof FirebaseAuthException)
                            ? ((FirebaseAuthException) e).getErrorCode()
                            : "FIREBASE_TOKEN_ERROR";
                    String safeMsg = mapFirebaseError(e) + " [" + errCode + "]";
                    EveAuthCoordinator.SyncOutcome outcome = new EveAuthCoordinator.SyncOutcome(
                            EveAuthCoordinator.SyncState.OFFLINE_RETRY_REQUIRED,
                            workingProfile,
                            0,
                            "firebase:getIdToken(true)",
                            errCode,
                            safeMsg,
                            true,
                            false
                    );
                    applySyncOutcome(syncAccount, outcome, callback);
                });
    }

    private void applySyncOutcome(int syncAccount, @NonNull EveAuthCoordinator.SyncOutcome outcome, @NonNull AuthCallback callback) {
        currentSyncState = outcome.state;
        lastSyncDiagnostic = outcome.message;
        FileLog.d("EveAuthManager: Cloud sync state=" + outcome.state
                + " http=" + outcome.httpStatus
                + " endpoint=" + outcome.endpoint
                + " code=" + outcome.errorCode);

        if (outcome.shouldSignOut) {
            org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
            unregisterConnectivityRetry();
            signOut(ApplicationLoader.applicationContext, () ->
                    postError(callback, outcome.message, outcome.state == EveAuthCoordinator.SyncState.ACCOUNT_DISABLED));
            return;
        }

        if (outcome.profile != null) {
            if (!org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(outcome.profile)) {
                org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
            }
            saveCachedProfileForAccount(syncAccount, outcome.profile);
        } else if (outcome.state == EveAuthCoordinator.SyncState.AUTH_EXPIRED
                || outcome.state == EveAuthCoordinator.SyncState.ACCOUNT_DISABLED) {
            org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        }

        if (outcome.shouldQueueOfflineRetry) {
            queueConnectivityRetry();
        } else {
            unregisterConnectivityRetry();
        }

        if (syncAccount == UserConfig.selectedAccount) {
            notifyListeners(true, outcome.profile, outcome.state, outcome.message);
            if (outcome.state == EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED) {
                EvePresenceManager.getInstance().triggerPresenceIfForeground();
            }
        }
        if (outcome.profile != null) {
            postSuccess(callback, outcome.profile, outcome);
        } else {
            postError(callback, outcome.message, false);
        }
    }

    private synchronized void queueConnectivityRetry() {
        if (offlineRetryQueued) {
            return;
        }
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            connectivityCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    if (isAuthenticated() && currentSyncState == EveAuthCoordinator.SyncState.OFFLINE_RETRY_REQUIRED) {
                        FileLog.d("EveAuthManager: Network available; retrying queued cloud profile sync.");
                        mainHandler.post(() -> reloadUserAndSync(new AuthCallback() {
                            @Override
                            public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                            }

                            @Override
                            public void onError(@NonNull String message, boolean accountDisabled) {
                            }
                        }));
                    }
                }
            };
            cm.registerDefaultNetworkCallback(connectivityCallback);
            offlineRetryQueued = true;
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: Could not register connectivity retry callback", t);
        }
    }

    private synchronized void unregisterConnectivityRetry() {
        if (!offlineRetryQueued) {
            return;
        }
        offlineRetryQueued = false;
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext != null && connectivityCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(connectivityCallback);
                }
            } catch (Throwable ignored) {
            }
        }
        connectivityCallback = null;
    }

    public void lockAdminSessionAndRestoreStudent(
            @Nullable Context context,
            int account,
            @Nullable Runnable onComplete) {
        ensureInitialized();
        bumpAccountGeneration(account);
        org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        try {
            org.telegram.ui.eve.premium.EvePremiumRepository.getInstance().onAccountChanged();
        } catch (Throwable ignored) {
        }
        EveTelegramSessionManager.getInstance().clearBoundEmailForAccount(account);
        lastSyncedStudentSignature = "";
        signOutInternal(context, true, () -> {
            if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
                ensureStudentSessionSilently(account, null);
            }
            if (onComplete != null) {
                mainHandler.post(onComplete);
            }
        });
    }

    public void signOutForTelegramLogout(int account, @Nullable Runnable onComplete) {
        bumpAccountGeneration(account);
        lastSyncedStudentSignature = "";
        boolean matchedFirebase = isFirebaseGoogleMatchedForAccount(account);
        clearStudentSessionForAccount(account);
        EveTelegramSessionManager.getInstance().clearTelegramSessionState(account);
        if (matchedFirebase) {
            signOutInternal(ApplicationLoader.applicationContext, true, onComplete);
            return;
        }
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().onAccountChanged();
        } catch (Throwable ignored) {
        }
        if (account == UserConfig.selectedAccount) {
            notifyListeners(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");
        }
        if (onComplete != null) {
            mainHandler.post(onComplete);
        }
    }

    public void signOut(@Nullable Context context, @Nullable Runnable onComplete) {
        signOutInternal(context, true, onComplete);
    }

    private void signOutInternal(@Nullable Context context, boolean preservePendingSubmits, @Nullable Runnable onComplete) {
        ensureInitialized();
        bumpAllAccountGenerations();
        org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        unregisterConnectivityRetry();
        pendingLinkCredential = null;
        pendingLinkEmail = null;
        lastSyncedStudentSignature = "";
        syncInFlight.set(false);
        clearCachedProfile(preservePendingSubmits);
        currentSyncState = EveAuthCoordinator.SyncState.SIGNED_IN;
        lastSyncDiagnostic = "";
        if (firebaseAuth != null) {
            try {
                firebaseAuth.signOut();
            } catch (Throwable t) {
                FileLog.e("EveAuthManager: Firebase signOut error", t);
            }
        }
        Context targetContext = context != null ? context : ApplicationLoader.applicationContext;
        if (targetContext != null) {
            try {
                CredentialManager credentialManager = CredentialManager.create(targetContext);
                credentialManager.clearCredentialStateAsync(
                        new ClearCredentialStateRequest(),
                        new CancellationSignal(),
                        ioExecutor,
                        new CredentialManagerCallback<Void, ClearCredentialException>() {
                            @Override
                            public void onResult(Void result) {
                                finishSignOut(onComplete);
                            }

                            @Override
                            public void onError(@NonNull ClearCredentialException e) {
                                finishSignOut(onComplete);
                            }
                        }
                );
                return;
            } catch (Throwable t) {
                FileLog.e("EveAuthManager: clearCredentialStateAsync error", t);
            }
        }
        finishSignOut(onComplete);
    }

    private void finishSignOut(@Nullable Runnable onComplete) {
        notifyListeners(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");
        if (onComplete != null) {
            mainHandler.post(onComplete);
        }
    }

    @Nullable
    private static String resolveDefaultWebClientId(@NonNull Context context) {
        int resId = context.getResources().getIdentifier("default_web_client_id", "string", context.getPackageName());
        if (resId == 0) {
            return null;
        }
        try {
            return context.getString(resId);
        } catch (Throwable t) {
            return null;
        }
    }

    private static EveUserProfile buildLocalProfile(@NonNull FirebaseUser user, @Nullable String overrideDisplayName) {
        String provider = user.isAnonymous() ? "anonymous" : "password";
        List<? extends UserInfo> providers = user.getProviderData();
        if (!user.isAnonymous() && providers != null) {
            for (UserInfo info : providers) {
                if (info != null && "google.com".equals(info.getProviderId())) {
                    provider = "google.com";
                    break;
                }
            }
        }
        String name = overrideDisplayName;
        if (name == null || name.trim().isEmpty()) {
            name = user.getDisplayName();
        }
        if ((name == null || name.trim().isEmpty()) && user.isAnonymous()) {
            name = EveTelegramSessionManager.getInstance().getLinkedTelegramDisplayName(UserConfig.selectedAccount);
        }
        if ((name == null || name.trim().isEmpty()) && user.getEmail() != null) {
            int at = user.getEmail().indexOf('@');
            name = at > 0 ? user.getEmail().substring(0, at) : "Student";
        }
        Uri photo = user.getPhotoUrl();
        long now = System.currentTimeMillis();
        long created = user.getMetadata() != null ? user.getMetadata().getCreationTimestamp() : now;
        long lastSignIn = user.getMetadata() != null ? user.getMetadata().getLastSignInTimestamp() : now;

        return new EveUserProfile(
                user.getUid(),
                "",
                name != null ? name : "Student",
                !user.isAnonymous() && user.getEmail() != null ? user.getEmail() : "",
                photo != null ? photo.toString() : "",
                provider,
                !user.isAnonymous() && user.isEmailVerified(),
                (!user.isAnonymous() && user.isEmailVerified()) ? EveUserProfile.STATUS_ACTIVE : EveUserProfile.STATUS_UNVERIFIED,
                false,
                false,
                "",
                "General",
                null,
                "",
                "",
                "",
                getClientAppVersion(),
                created,
                now,
                lastSignIn,
                false
        );
    }

    private static EveUserProfile buildTelegramStudentLocalProfile(int account, @Nullable String overrideDisplayName) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        String tgUserId = tg.getLinkedTelegramUserId(account);
        String uid = (tgUserId != null && !tgUserId.trim().isEmpty()) ? ("tg:" + tgUserId.trim()) : ("slot:" + account);
        String name = overrideDisplayName;
        if (name == null || name.trim().isEmpty()) {
            name = tg.getLinkedTelegramDisplayName(account);
        }
        if (name == null || name.trim().isEmpty()) {
            name = "Student";
        }
        String username = tg.getLinkedTelegramUsername(account);
        String phone = tg.getLinkedTelegramPhone(account);
        String bio = tg.getLinkedTelegramBio(account);
        long now = System.currentTimeMillis();
        return new EveUserProfile(
                uid,
                "",
                name.trim(),
                "",
                "",
                "telegram_student",
                false,
                EveUserProfile.STATUS_UNVERIFIED,
                false,
                false,
                username != null ? username : "",
                "Not set",
                null,
                bio != null ? bio : "",
                "",
                phone != null ? phone : "",
                getClientAppVersion(),
                now,
                now,
                now,
                false
        );
    }

    @NonNull
    public static String getClientAppVersion() {
        try {
            if (ApplicationLoader.applicationContext != null) {
                android.content.pm.PackageInfo pInfo = ApplicationLoader.applicationContext.getPackageManager()
                        .getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
                if (pInfo != null && pInfo.versionName != null && !pInfo.versionName.trim().isEmpty()) {
                    return pInfo.versionName.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return BuildVars.BUILD_VERSION_STRING != null ? BuildVars.BUILD_VERSION_STRING : "";
    }

    @Nullable
    public String resolveUsableTokenSync(boolean forceRefresh) {
        final int account = UserConfig.selectedAccount;
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return null;
        }
        ensureInitialized();
        if (isFirebaseGoogleMatchedForAccount(account)) {
            FirebaseUser user = getCurrentUser();
            if (user != null) {
                try {
                    com.google.firebase.auth.GetTokenResult res =
                            com.google.android.gms.tasks.Tasks.await(user.getIdToken(forceRefresh), 8, TimeUnit.SECONDS);
                    if (res != null && !TextUtils.isEmpty(res.getToken())) {
                        return res.getToken();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        final String capturedScope = resolveAccountScopeKey(account);
        final long capturedGeneration = getAccountGeneration(account);
        String tgUserId = tg.getLinkedTelegramUserId(account);
        if (tgUserId == null || tgUserId.trim().isEmpty()) {
            return null;
        }
        final String capturedTgUserId = tgUserId.trim();
        final String expectedUid = "tg:" + capturedTgUserId;
        Object lock = studentSessionLocks.computeIfAbsent(capturedScope, k -> new Object());
        synchronized (lock) {
            if (capturedGeneration != getAccountGeneration(account)
                    || !capturedScope.equals(resolveAccountScopeKey(account))
                    || !capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)))) {
                return null;
            }
            if (!forceRefresh) {
                StudentTokenRecord rec = getValidStudentTokenRecordForIdentity(
                        account, capturedScope, capturedTgUserId, STUDENT_JWT_REFRESH_MARGIN_MS);
                if (rec != null && !TextUtils.isEmpty(rec.token)) {
                    return rec.token;
                }
            }
            try {
                EveBackendClient.StudentSessionResponse resp = fetchVerifiedStudentSession(
                        account, capturedScope, capturedTgUserId,
                        tg.getLinkedTelegramDisplayName(account),
                        tg.getLinkedTelegramUsername(account),
                        tg.getLinkedTelegramPhone(account),
                        null, null, null, getClientAppVersion(), forceRefresh);
                String respUid = resp.uid != null ? resp.uid.trim() : "";
                if (!expectedUid.equals(respUid)) {
                    return null;
                }
                if (!saveStudentTokenRecordForIdentity(account, capturedScope, capturedTgUserId, capturedGeneration, resp)) {
                    return null;
                }
                return resp.token;
            } catch (EveBackendClient.BackendException be) {
                if ((be.kind == EveBackendClient.ErrorKind.ACCOUNT_DISABLED || be.httpStatus == 403)
                        && capturedGeneration == getAccountGeneration(account)
                        && capturedScope.equals(resolveAccountScopeKey(account))
                        && capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(account)))) {
                    clearStudentSessionForAccount(account);
                }
                return null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    @Nullable
    private EveUserProfile uploadTelegramProfileAvatarIfNeeded(int account, @NonNull String token, @NonNull EveUserProfile currentProfile) {
        try {
            if (EveUserProfile.isSafePhotoUrl(currentProfile.photoUrl)) {
                return null;
            }
            TLRPC.User tgUser = UserConfig.getInstance(account).getCurrentUser();
            if (tgUser == null || tgUser.photo == null) {
                return null;
            }
            TLRPC.FileLocation loc = tgUser.photo.photo_big != null ? tgUser.photo.photo_big : tgUser.photo.photo_small;
            if (loc == null) {
                return null;
            }
            File avatarFile = FileLoader.getInstance(account).getPathToAttach(loc, true);
            if (avatarFile == null || !avatarFile.exists() || avatarFile.length() < 12L || avatarFile.length() > 1024L * 1024L) {
                return null;
            }
            byte[] bytes;
            try (FileInputStream fis = new FileInputStream(avatarFile);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = fis.read(buf)) != -1) {
                    bos.write(buf, 0, read);
                }
                bytes = bos.toByteArray();
            }
            String mime = detectRasterMimeForAvatar(bytes);
            if (mime == null) {
                return null;
            }
            String uploadedUrl = backendClient.uploadStudentAvatar(token, bytes, mime);
            if (!EveUserProfile.isSafePhotoUrl(uploadedUrl)) {
                return null;
            }
            return currentProfile.withBackendSync(
                    currentProfile.eveId,
                    currentProfile.displayName,
                    currentProfile.username,
                    currentProfile.category,
                    currentProfile.pwd,
                    currentProfile.bio,
                    currentProfile.dob,
                    currentProfile.phone,
                    uploadedUrl,
                    currentProfile.appVersion,
                    currentProfile.isAdmin,
                    currentProfile.isOwner,
                    System.currentTimeMillis());
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static String detectRasterMimeForAvatar(byte[] b) {
        if (b == null || b.length < 12 || b.length > 1024 * 1024) {
            return null;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) {
            return "image/jpeg";
        }
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) {
            return "image/png";
        }
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46
                && (b[8] & 0xFF) == 0x57 && (b[9] & 0xFF) == 0x45 && (b[10] & 0xFF) == 0x42 && (b[11] & 0xFF) == 0x50) {
            return "image/webp";
        }
        return null;
    }

    private void saveCachedProfile(@NonNull EveUserProfile profile) {
        saveCachedProfileForAccount(UserConfig.selectedAccount, profile);
    }

    private void saveCachedProfileForAccount(int account, @NonNull EveUserProfile profile) {
        String scope = resolveAccountScopeKey(account);
        saveCachedProfileForIdentity(account, scope, getAccountGeneration(account), profile);
    }

    public boolean saveCachedProfileForIdentity(
            int account,
            @NonNull String capturedScope,
            long capturedGeneration,
            @NonNull EveUserProfile profile) {
        return saveCachedProfileForIdentity(account, capturedScope, capturedGeneration, null, profile);
    }

    public boolean saveCachedProfileForIdentity(
            int account,
            @NonNull String capturedScope,
            long capturedGeneration,
            @Nullable String expectedOwnerUid,
            @NonNull EveUserProfile profile) {
        String profileUid = profile.uid != null ? profile.uid.trim() : "";
        String cleanExpected = expectedOwnerUid != null ? expectedOwnerUid.trim() : "";
        if (capturedScope.trim().isEmpty()
                || profileUid.isEmpty()
                || (!cleanExpected.isEmpty() && !cleanExpected.equals(profileUid))
                || capturedGeneration != getAccountGeneration(account)
                || !capturedScope.equals(resolveAccountScopeKey(account))) {
            return false;
        }
        accountProfileCache.put(capturedScope, profile);
        boolean isSelected = account == UserConfig.selectedAccount;
        if (isSelected) {
            cachedProfile = profile;
        }
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext != null) {
            SharedPreferences.Editor editor = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
            String json = profile.toJson().toString();
            editor.putString(KEY_ACCOUNT_PROFILE_PREFIX + capturedScope, json);
            if (isSelected) {
                editor.putString(KEY_CACHED_PROFILE, json);
            }
            editor.apply();
        }
        return true;
    }

    private void clearCachedProfile() {
        clearCachedProfile(true);
    }

    private void clearCachedProfile(boolean preservePendingSubmits) {
        bumpAllAccountGenerations();
        String selectedScope = resolveAccountScopeKey(UserConfig.selectedAccount);
        cachedProfile = null;
        accountProfileCache.clear();
        studentTokenCache.clear();
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().clearCacheOnSignOut(preservePendingSubmits);
        } catch (Throwable ignored) {
        }
        try {
            org.telegram.ui.eve.admin.EveAdminRepository.getInstance().clearOnSignOut();
        } catch (Throwable ignored) {
        }
        try {
            org.telegram.ui.eve.premium.EvePremiumRepository.getInstance().clearOnSignOut();
        } catch (Throwable ignored) {
        }
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext != null) {
            SharedPreferences.Editor editor = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
            if (preservePendingSubmits) {
                // Non-destructive sign-out clears only the active slot's cached profile while
                // preserving other Telegram slots and any pending delete-cleanup markers.
                editor.remove(KEY_CACHED_PROFILE)
                        .remove(KEY_ACCOUNT_PROFILE_PREFIX + selectedScope);
            } else {
                editor.clear();
            }
            editor.apply();
        }
    }

    private static final class DeleteCleanupObligation {
        static final String STATE_PREPARED = "PREPARED";
        static final String STATE_CONFIRMED = "CONFIRMED";

        final String uid;
        final int account;
        final String scope;
        final String tgUserId;
        String state;
        boolean examDone;
        boolean premiumDone;
        boolean sessionDone;

        DeleteCleanupObligation(
                String uid,
                int account,
                String scope,
                String tgUserId,
                String state,
                boolean examDone,
                boolean premiumDone,
                boolean sessionDone) {
            this.uid = uid;
            this.account = account;
            this.scope = scope;
            this.tgUserId = tgUserId;
            this.state = STATE_PREPARED.equals(state) ? STATE_PREPARED : STATE_CONFIRMED;
            this.examDone = examDone;
            this.premiumDone = premiumDone;
            this.sessionDone = sessionDone;
        }

        boolean isConfirmed() {
            return STATE_CONFIRMED.equals(state);
        }

        boolean isPrepared() {
            return STATE_PREPARED.equals(state);
        }

        String toJsonString() throws Exception {
            JSONObject obj = new JSONObject();
            obj.put("v", 2);
            obj.put("state", state);
            obj.put("uid", uid);
            obj.put("account", account);
            obj.put("scope", scope);
            obj.put("tgUserId", tgUserId);
            obj.put("examDone", examDone);
            obj.put("premiumDone", premiumDone);
            obj.put("sessionDone", sessionDone);
            return obj.toString();
        }

        @Nullable
        static DeleteCleanupObligation parse(@Nullable String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return null;
            }
            String trimmed = raw.trim();
            if (!trimmed.startsWith("{")) {
                return null;
            }
            try {
                JSONObject obj = new JSONObject(trimmed);
                if (obj.optInt("v", 0) != 2) {
                    return null;
                }
                String rawState = obj.optString("state", "").trim();
                String state;
                if (rawState.isEmpty()) {
                    // Backward compatibility: v2 markers written before state tracking existed only post-confirmation.
                    state = STATE_CONFIRMED;
                } else if (STATE_PREPARED.equals(rawState) || STATE_CONFIRMED.equals(rawState)) {
                    state = rawState;
                } else {
                    return null;
                }
                String uid = obj.optString("uid", "").trim();
                int account = obj.optInt("account", -1);
                String scope = obj.optString("scope", "").trim();
                String tgUserId = obj.optString("tgUserId", "").trim();
                if (uid.isEmpty() || account < 0 || scope.isEmpty()) {
                    return null;
                }
                return new DeleteCleanupObligation(
                        uid,
                        account,
                        scope,
                        tgUserId,
                        state,
                        obj.optBoolean("examDone", false),
                        obj.optBoolean("premiumDone", false),
                        obj.optBoolean("sessionDone", false));
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private boolean persistPendingDeleteCleanup(@NonNull DeleteCleanupObligation obligation) {
        String token = org.telegram.ui.eve.storage.EveStorage.buildOwnerScopeToken(obligation.uid);
        Context appContext = ApplicationLoader.applicationContext;
        if (token.isEmpty() || appContext == null) {
            return false;
        }
        try {
            return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_PENDING_DELETE_CLEANUP_PREFIX + token, obligation.toJsonString())
                    .commit();
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: persistPendingDeleteCleanup failed", t);
            return false;
        }
    }

    private boolean removePendingDeleteCleanup(@NonNull String ownerUid) {
        String token = org.telegram.ui.eve.storage.EveStorage.buildOwnerScopeToken(ownerUid);
        Context appContext = ApplicationLoader.applicationContext;
        if (token.isEmpty() || appContext == null) {
            return false;
        }
        try {
            return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_PENDING_DELETE_CLEANUP_PREFIX + token)
                    .commit();
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: removePendingDeleteCleanup failed", t);
            return false;
        }
    }

    public boolean hasPendingDeletedOwnerCleanup(@NonNull String ownerUid) {
        return !getPendingDeleteCleanupState(ownerUid).isEmpty();
    }

    @NonNull
    public String getPendingDeleteCleanupState(@NonNull String ownerUid) {
        String token = org.telegram.ui.eve.storage.EveStorage.buildOwnerScopeToken(ownerUid);
        Context appContext = ApplicationLoader.applicationContext;
        if (token.isEmpty() || appContext == null) {
            return "";
        }
        try {
            String val = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_PENDING_DELETE_CLEANUP_PREFIX + token, null);
            if (val == null || val.trim().isEmpty()) {
                return "";
            }
            DeleteCleanupObligation parsed = DeleteCleanupObligation.parse(val);
            return parsed != null ? parsed.state : "LEGACY";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Resolves a legacy UID-only marker strictly without adopting mutable {@code UserConfig.selectedAccount}.
     * Returns null when the originating account cannot be proven unambiguously.
     */
    @Nullable
    private DeleteCleanupObligation resolveLegacyMarkerSafely(@NonNull String legacyUid) {
        String clean = legacyUid.trim();
        if (clean.isEmpty()) {
            return null;
        }
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        int matchedAccount = -1;
        String matchedScope = "";
        String matchedTgId = "";
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            String tgId = safeTrim(tg.getLinkedTelegramUserId(i));
            String scope = resolveAccountScopeKey(i);
            String expectedUid = !tgId.isEmpty() ? ("tg:" + tgId) : "";
            String storedUid = safeTrim(getUidForAccountSync(i));
            if (clean.equals(expectedUid) || (!storedUid.isEmpty() && clean.equals(storedUid))) {
                if (matchedAccount != -1) {
                    // Ambiguous across multiple slots: refuse to guess.
                    return null;
                }
                matchedAccount = i;
                matchedScope = scope;
                matchedTgId = tgId;
            }
        }
        if (matchedAccount < 0 || matchedScope.isEmpty()) {
            return null;
        }
        return new DeleteCleanupObligation(
                clean, matchedAccount, matchedScope, matchedTgId, DeleteCleanupObligation.STATE_CONFIRMED, false, false, false);
    }

    private boolean isObligationStillSameAccount(
            @NonNull DeleteCleanupObligation obligation,
            long expectedGeneration) {
        if (expectedGeneration < 0L) {
            return false;
        }
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        return expectedGeneration == getAccountGeneration(obligation.account)
                && obligation.scope.equals(resolveAccountScopeKey(obligation.account))
                && obligation.tgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(obligation.account)));
    }

    private boolean executeObligationSteps(
            @NonNull DeleteCleanupObligation obligation,
            long expectedGeneration,
            boolean markerAlreadyPersisted,
            boolean skipSessionOnStaleActiveSlot) {
        if (!obligation.isConfirmed()) {
            return false;
        }
        boolean markerOk = markerAlreadyPersisted && persistPendingDeleteCleanup(obligation);

        if (!obligation.premiumDone) {
            boolean premiumOk;
            try {
                premiumOk = org.telegram.ui.eve.premium.EvePremiumRepository.getInstance()
                        .clearForDeletedOwnerChecked(obligation.account, obligation.scope, obligation.uid);
            } catch (Throwable t) {
                premiumOk = false;
                FileLog.e("EveAuthManager: premium clearForDeletedOwnerChecked failed", t);
            }
            if (premiumOk) {
                obligation.premiumDone = true;
                markerOk = persistPendingDeleteCleanup(obligation) && markerOk;
            }
        }

        if (!obligation.examDone) {
            boolean clearActiveExam = !skipSessionOnStaleActiveSlot
                    && isObligationStillSameAccount(obligation, expectedGeneration)
                    && obligation.account == UserConfig.selectedAccount;
            org.telegram.ui.eve.storage.EveStorage.PendingClearResult examRes =
                    org.telegram.ui.eve.exams.EveExamRepository.getInstance()
                            .clearDeletedOwnerExamData(obligation.account, obligation.uid, clearActiveExam);
            if (examRes.ok) {
                obligation.examDone = true;
                markerOk = persistPendingDeleteCleanup(obligation) && markerOk;
            }
        }

        if (!obligation.sessionDone) {
            boolean stillSame = !skipSessionOnStaleActiveSlot
                    && isObligationStillSameAccount(obligation, expectedGeneration);
            boolean sameScope = obligation.scope.equals(resolveAccountScopeKey(obligation.account));
            if (obligation.account == UserConfig.selectedAccount && sameScope
                    && (skipSessionOnStaleActiveSlot || (expectedGeneration >= 0L && !stillSame))) {
                // Account switched A -> B -> A onto the active slot;
                // never wipe the newly active session or claim session cleanup succeeded.
            } else {
                boolean clearActiveSession = stillSame && obligation.account == UserConfig.selectedAccount;
                boolean sessionOk = clearStudentSessionForScope(
                        obligation.account, obligation.scope, obligation.uid, clearActiveSession, true);
                if (sessionOk) {
                    obligation.sessionDone = true;
                    markerOk = persistPendingDeleteCleanup(obligation) && markerOk;
                }
            }
        }

        if (!skipSessionOnStaleActiveSlot
                && isObligationStillSameAccount(obligation, expectedGeneration)
                && obligation.account == UserConfig.selectedAccount) {
            notifyListeners(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");
        }

        boolean allStepsDone = obligation.examDone && obligation.premiumDone && obligation.sessionDone;
        if (allStepsDone && markerOk) {
            return removePendingDeleteCleanup(obligation.uid);
        }
        return false;
    }

    private boolean completeConfirmedObligation(
            @NonNull DeleteCleanupObligation obligation,
            long capturedGeneration,
            boolean markerAlreadyPersisted,
            @Nullable long[] outExpectedGen) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        boolean stillSameAccount = capturedGeneration == getAccountGeneration(obligation.account)
                && obligation.account == UserConfig.selectedAccount
                && obligation.scope.equals(resolveAccountScopeKey(obligation.account))
                && obligation.tgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(obligation.account)));
        long expectedGen = stillSameAccount ? bumpAccountGeneration(obligation.account) : -1L;
        if (outExpectedGen != null && outExpectedGen.length > 0) {
            outExpectedGen[0] = expectedGen;
        }
        boolean staleSameActiveSlot = !stillSameAccount
                && obligation.account == UserConfig.selectedAccount
                && obligation.scope.equals(resolveAccountScopeKey(obligation.account));
        return executeObligationSteps(obligation, expectedGen, markerAlreadyPersisted, staleSameActiveSlot);
    }

    /**
     * Retries any durable post-deletion local cleanups recorded after confirmed server deletion.
     * Targets strictly each obligation's originating account database and never adopts
     * mutable {@code UserConfig.selectedAccount}. Must be invoked off the main thread.
     */
    public boolean retryPendingDeletedOwnerCleanups() {
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null) {
            return true;
        }
        boolean allOk = true;
        try {
            SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            Map<String, ?> all = prefs.getAll();
            if (all == null || all.isEmpty()) {
                return true;
            }
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String k = entry.getKey();
                if (k == null || !k.startsWith(KEY_PENDING_DELETE_CLEANUP_PREFIX)) {
                    continue;
                }
                Object v = entry.getValue();
                String raw = v instanceof String ? ((String) v).trim() : "";
                if (raw.isEmpty()) {
                    if (!prefs.edit().remove(k).commit()) {
                        allOk = false;
                    }
                    continue;
                }
                DeleteCleanupObligation obligation = DeleteCleanupObligation.parse(raw);
                if (obligation != null) {
                    String expectedKey = KEY_PENDING_DELETE_CLEANUP_PREFIX
                            + org.telegram.ui.eve.storage.EveStorage.buildOwnerScopeToken(obligation.uid);
                    if (!k.equals(expectedKey)) {
                        allOk = false;
                        continue;
                    }
                } else {
                    // Legacy UID-only marker: resolve strictly without guessing selectedAccount.
                    obligation = resolveLegacyMarkerSafely(raw);
                    if (obligation == null) {
                        allOk = false;
                        continue;
                    }
                    String expectedKey = KEY_PENDING_DELETE_CLEANUP_PREFIX
                            + org.telegram.ui.eve.storage.EveStorage.buildOwnerScopeToken(obligation.uid);
                    if (!k.equals(expectedKey)) {
                        allOk = false;
                        continue;
                    }
                }
                if (obligation.isPrepared()) {
                    // Remote deletion outcome is unconfirmed; never erase recoverable local data.
                    allOk = false;
                    continue;
                }
                if (!executeObligationSteps(obligation, -1L, true, false)) {
                    allOk = false;
                }
            }
        } catch (Throwable t) {
            FileLog.e("EveAuthManager: retryPendingDeletedOwnerCleanups failed", t);
            return false;
        }
        return allOk;
    }

    /**
     * Executes checked post-deletion local cleanup for a confirmed deleted owner without
     * requiring authentication. Preserves unrelated accounts when identity has switched.
     * Must be invoked off the main thread.
     */
    public boolean completeConfirmedAccountDeletionLocalCleanup(
            int targetAccount,
            @NonNull String capturedScope,
            @NonNull String capturedTgUserId,
            @NonNull String capturedUid,
            long capturedGeneration) {
        String cleanUid = capturedUid.trim();
        if (targetAccount < 0 || cleanUid.isEmpty() || capturedScope.trim().isEmpty()) {
            return false;
        }
        DeleteCleanupObligation obligation = new DeleteCleanupObligation(
                cleanUid,
                targetAccount,
                capturedScope.trim(),
                capturedTgUserId.trim(),
                DeleteCleanupObligation.STATE_CONFIRMED,
                false,
                false,
                false);
        return completeConfirmedObligation(obligation, capturedGeneration, true, null);
    }

    private static String mapFirebaseError(@Nullable Exception e) {
        if (e instanceof FirebaseAuthException) {
            return EveAuthValidator.mapAuthErrorMessage(((FirebaseAuthException) e).getErrorCode(), e.getMessage());
        }
        return EveAuthValidator.mapAuthErrorMessage(null, e != null ? e.getMessage() : null);
    }

    private static boolean isDisabledError(@Nullable Exception e) {
        if (e instanceof FirebaseAuthException) {
            return "ERROR_USER_DISABLED".equals(((FirebaseAuthException) e).getErrorCode());
        }
        return e != null && e.getMessage() != null && e.getMessage().toLowerCase().contains("disabled");
    }

    private void notifySimpleError(@Nullable SimpleCallback callback, @NonNull String message) {
        if (callback == null) {
            return;
        }
        mainHandler.post(() -> callback.onError(message));
    }

    public void updateEveProfileFields(@NonNull JSONObject updates, @Nullable SimpleCallback callback) {
        updateEveProfileFieldsInternal(updates, true, callback);
    }

    private void updateEveProfileFieldsInternal(@NonNull JSONObject updates, boolean allowRetryOn401, @Nullable SimpleCallback callback) {
        final int targetAccount = UserConfig.selectedAccount;
        if (!EveTelegramSessionManager.getInstance().isRealMtprotoSession(targetAccount)) {
            notifySimpleError(callback, "Active Telegram session is required.");
            return;
        }
        ensureStudentToken(targetAccount, !allowRetryOn401, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                notifySimpleError(callback, !TextUtils.isEmpty(errorMessage) ? errorMessage : "Authentication token unavailable.");
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    backendClient.updateUserProfile(token, updates);
                    EveUserProfile current = resolveCachedProfileForAccount(targetAccount);
                    if (current != null) {
                        Boolean nextPwd = updates.has("pwd")
                                ? (updates.isNull("pwd") ? null : Boolean.valueOf(updates.optBoolean("pwd", false)))
                                : current.pwd;
                        EveUserProfile updated = current.withBackendSync(
                                current.eveId,
                                updates.has("displayName") ? updates.optString("displayName", current.displayName) : current.displayName,
                                updates.has("username") ? updates.optString("username", current.username) : current.username,
                                updates.has("category") ? updates.optString("category", current.category) : current.category,
                                nextPwd,
                                updates.has("bio") ? updates.optString("bio", current.bio) : current.bio,
                                updates.has("dob") ? updates.optString("dob", current.dob) : current.dob,
                                updates.has("phone") ? updates.optString("phone", current.phone) : current.phone,
                                updates.has("photoUrl") ? updates.optString("photoUrl", current.photoUrl) : current.photoUrl,
                                current.appVersion,
                                current.isAdmin,
                                current.isOwner,
                                System.currentTimeMillis()
                        );
                        saveCachedProfileForAccount(targetAccount, updated);
                    }
                    mainHandler.post(() -> {
                        NotificationCenter.getInstance(targetAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
                        NotificationCenter.getInstance(targetAccount).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME);
                        if (callback != null) {
                            callback.onSuccess("Profile saved to EVE Cloud.");
                        }
                    });
                } catch (EveBackendClient.BackendException be) {
                    if (be.unauthorized && allowRetryOn401) {
                        updateEveProfileFieldsInternal(updates, false, callback);
                        return;
                    }
                    String msg = be.getMessage() != null ? be.getMessage() : "Could not update EVE profile.";
                    notifySimpleError(callback, msg);
                } catch (Throwable t) {
                    String msg = t.getMessage() != null ? t.getMessage() : "Could not update EVE profile.";
                    notifySimpleError(callback, msg);
                }
            });
        });
    }

    public void deleteEveAccount(@Nullable Activity activity, @Nullable SimpleCallback callback) {
        final int targetAccount = UserConfig.selectedAccount;
        if (!isSessionMatchedForAccount(targetAccount)) {
            notifySimpleError(callback, "Please sign in to EVE for this account first.");
            return;
        }
        final EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        final String capturedScope = resolveAccountScopeKey(targetAccount);
        final String capturedTgUserId = safeTrim(tg.getLinkedTelegramUserId(targetAccount));
        final String capturedUid = safeTrim(getUidForAccountSync(targetAccount));
        final long capturedGeneration = getAccountGeneration(targetAccount);
        if (capturedUid.isEmpty()) {
            notifySimpleError(callback, "Unable to verify account identity for deletion.");
            return;
        }
        ensureStudentToken(targetAccount, true, (token, errorMessage) -> {
            if (targetAccount != UserConfig.selectedAccount
                    || capturedGeneration != getAccountGeneration(targetAccount)
                    || !capturedScope.equals(resolveAccountScopeKey(targetAccount))
                    || !capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(targetAccount)))) {
                notifySimpleError(callback, "Account changed during deletion.");
                return;
            }
            if (token == null || token.trim().isEmpty()) {
                notifySimpleError(callback, !TextUtils.isEmpty(errorMessage) ? errorMessage : "Authentication token unavailable.");
                return;
            }
            ioExecutor.execute(() -> {
                if (targetAccount != UserConfig.selectedAccount
                        || capturedGeneration != getAccountGeneration(targetAccount)
                        || !capturedScope.equals(resolveAccountScopeKey(targetAccount))
                        || !capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(targetAccount)))) {
                    notifySimpleError(callback, "Account changed during deletion.");
                    return;
                }
                DeleteCleanupObligation obligation = new DeleteCleanupObligation(
                        capturedUid,
                        targetAccount,
                        capturedScope,
                        capturedTgUserId,
                        DeleteCleanupObligation.STATE_PREPARED,
                        false,
                        false,
                        false);
                if (!persistPendingDeleteCleanup(obligation)) {
                    // Never initiate irreversible remote deletion without durable local recovery readiness.
                    notifySimpleError(callback, "Unable to prepare local recovery state. Account deletion was not started.");
                    return;
                }
                if (targetAccount != UserConfig.selectedAccount
                        || capturedGeneration != getAccountGeneration(targetAccount)
                        || !capturedScope.equals(resolveAccountScopeKey(targetAccount))
                        || !capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(targetAccount)))) {
                    removePendingDeleteCleanup(capturedUid);
                    notifySimpleError(callback, "Account changed during deletion.");
                    return;
                }
                try {
                    backendClient.deleteAccount(token);
                } catch (EveBackendClient.BackendException be) {
                    // Definitive 4xx rejection did not delete remote account; uncertain outcomes keep PREPARED marker.
                    if (be.httpStatus >= 400 && be.httpStatus < 500) {
                        removePendingDeleteCleanup(capturedUid);
                        String msg = be.getMessage() != null ? be.getMessage() : "Could not delete EVE account.";
                        notifySimpleError(callback, msg);
                        return;
                    }
                    String msg = be.getMessage() != null
                            ? be.getMessage()
                            : "Could not confirm account deletion with server. Local data was preserved.";
                    notifySimpleError(callback, msg);
                    return;
                } catch (Throwable t) {
                    // Uncertain remote outcome (timeout/IO error): preserve all local data and keep PREPARED marker.
                    String msg = t.getMessage() != null
                            ? t.getMessage()
                            : "Could not confirm account deletion with server. Local data was preserved.";
                    notifySimpleError(callback, msg);
                    return;
                }
                obligation.state = DeleteCleanupObligation.STATE_CONFIRMED;
                boolean confirmedPersisted = persistPendingDeleteCleanup(obligation);
                long[] outExpectedGen = new long[] { -1L };
                boolean cleanupComplete = completeConfirmedObligation(
                        obligation, capturedGeneration, confirmedPersisted, outExpectedGen);
                long expectedGen = outExpectedGen[0];
                if (!cleanupComplete) {
                    if (!confirmedPersisted) {
                        notifySimpleError(callback, "EVE account deleted on server, but local recovery state could not be saved and local cleanup is incomplete.");
                    } else {
                        notifySimpleError(callback, "EVE account deleted on server, but local cleanup is incomplete and will retry automatically.");
                    }
                    return;
                }
                mainHandler.post(() -> {
                    boolean stillSelected = expectedGen >= 0L
                            && targetAccount == UserConfig.selectedAccount
                            && expectedGen == getAccountGeneration(targetAccount)
                            && capturedScope.equals(resolveAccountScopeKey(targetAccount))
                            && capturedTgUserId.equals(safeTrim(tg.getLinkedTelegramUserId(targetAccount)));
                    if (stillSelected && isFirebaseGoogleMatchedForAccount(targetAccount)) {
                        signOut(activity, () -> {
                            if (callback != null) {
                                callback.onSuccess("EVE account deleted.");
                            }
                        });
                        return;
                    }
                    if (callback != null) {
                        callback.onSuccess("EVE account deleted.");
                    }
                });
            });
        });
    }

    private void postSuccess(
            @NonNull AuthCallback callback,
            @NonNull EveUserProfile profile,
            @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
        mainHandler.post(() -> callback.onSuccess(profile, syncOutcome));
    }

    private void postError(@NonNull AuthCallback callback, @NonNull String message, boolean disabled) {
        mainHandler.post(() -> callback.onError(message, disabled));
    }
}
