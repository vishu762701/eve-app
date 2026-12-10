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
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.BasePermissionsActivity;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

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

    private static volatile EveAuthManager instance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<SessionListener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean syncInFlight = new AtomicBoolean(false);
    private final EveBackendClient backendClient;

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

    public interface SessionListener {
        void onSessionChanged(
                boolean authenticated,
                @Nullable EveUserProfile profile,
                @NonNull EveAuthCoordinator.SyncState syncState,
                @NonNull String diagnosticMessage);
    }

    private final FirebaseAuth.AuthStateListener authStateListener = auth -> {
        FirebaseUser user = auth.getCurrentUser();
        if (user == null) {
            clearCachedProfile();
            currentSyncState = EveAuthCoordinator.SyncState.SIGNED_IN;
            lastSyncDiagnostic = "";
            unregisterConnectivityRetry();
            notifyListeners(false, null, currentSyncState, "");
        } else {
            EveUserProfile profile = cachedProfile;
            if (profile == null || !user.getUid().equals(profile.uid)) {
                profile = buildLocalProfile(user, null);
                saveCachedProfile(profile);
            }
            if (!isSessionMatchedForAccount(UserConfig.selectedAccount)) {
                notifyListeners(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");
                return;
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
                boolean realTelegram = EveTelegramSessionManager.getInstance().isRealMtprotoSession(account);
                if (!realTelegram) {
                    clearCachedProfile();
                    if (onSessionInvalidated != null) {
                        mainHandler.post(onSessionInvalidated);
                    }
                    return;
                }
                ensureInitialized();
                if (isSignedInAccount()) {
                    FirebaseUser current = getCurrentUser();
                    if (current != null && !current.isAnonymous()) {
                        EveUserProfile cached = getCachedProfile();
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
                    SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    cachedProfile = EveUserProfile.fromJson(prefs.getString(KEY_CACHED_PROFILE, null));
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

    @Nullable
    public String getCurrentFirebaseEmail() {
        FirebaseUser user = getCurrentUser();
        if (user == null || user.isAnonymous()) {
            return null;
        }
        return EveTelegramSessionManager.normalizeEmail(user.getEmail());
    }

    public boolean isSessionMatchedForAccount(int account) {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(account)) {
            return false;
        }
        FirebaseUser user = getCurrentUser();
        if (user == null) {
            return false;
        }
        if (user.isAnonymous()) {
            return true;
        }
        String boundEmail = tg.getBoundEmailForAccount(account);
        String fbEmail = EveTelegramSessionManager.normalizeEmail(user.getEmail());
        return boundEmail != null && fbEmail != null && boundEmail.equals(fbEmail);
    }

    public void onActiveTelegramAccountChanged(int account) {
        lastSyncedStudentSignature = "";
        org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        if (!isSessionMatchedForAccount(account)) {
            syncInFlight.set(false);
            currentSyncState = EveAuthCoordinator.SyncState.SIGNED_IN;
            lastSyncDiagnostic = "";
            unregisterConnectivityRetry();
            try {
                EveLocalDiskCache.getInstance().clearAll();
            } catch (Throwable ignored) {
            }
            try {
                org.telegram.ui.eve.exams.EveExamRepository.getInstance().clearCacheOnSignOut();
            } catch (Throwable ignored) {
            }
            try {
                org.telegram.ui.eve.admin.EveAdminRepository.getInstance().invalidateCache();
            } catch (Throwable ignored) {
            }
            notifyListeners(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");
            if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
                ensureStudentSessionSilently(account, null);
            }
        } else {
            EveUserProfile profile = getCachedProfile();
            if (!org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(profile)) {
                org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
            }
            notifyListeners(true, profile, currentSyncState, lastSyncDiagnostic);
            if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
                ensureStudentSessionSilently(account, null);
            }
        }
    }

    public boolean isAuthenticated() {
        return getCurrentUser() != null && isSessionMatchedForAccount(UserConfig.selectedAccount);
    }

    public boolean isSignedInAccount() {
        EveTelegramSessionManager tg = EveTelegramSessionManager.getInstance();
        if (!tg.isRealMtprotoSession(UserConfig.selectedAccount)) {
            return false;
        }
        if (!initialized) {
            ensureCachedProfileLoaded();
            EveUserProfile profile = cachedProfile;
            if (profile == null || profile.uid == null || profile.uid.isEmpty()) {
                return false;
            }
            if ("anonymous".equalsIgnoreCase(profile.authProvider)) {
                return true;
            }
            String boundEmail = tg.getBoundEmailForAccount(UserConfig.selectedAccount);
            String cachedEmail = EveTelegramSessionManager.normalizeEmail(profile.email);
            return boundEmail != null && cachedEmail != null && boundEmail.equals(cachedEmail);
        }
        return isFirebaseSignedInGlobally() && isSessionMatchedForAccount(UserConfig.selectedAccount);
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
        if (!initialized) {
            ensureCachedProfileLoaded();
            return isSignedInAccount() ? cachedProfile : null;
        }
        FirebaseUser user = getCurrentUser();
        if (user == null || !isSessionMatchedForAccount(UserConfig.selectedAccount)) {
            return null;
        }
        EveUserProfile local = cachedProfile;
        if (local == null || !user.getUid().equals(profileUid(local))) {
            local = buildLocalProfile(user, null);
            saveCachedProfile(local);
        }
        return local;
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
            if (firebaseAuth == null) {
                if (callback != null) {
                    postError(callback, "Authentication service is unavailable.", false);
                }
                return;
            }
            String tgUserId = tg.getLinkedTelegramUserId(account);
            String tgDisplayName = tg.getLinkedTelegramDisplayName(account);
            String tgUsername = tg.getLinkedTelegramUsername(account);
            String signature = account + "|" + (tgUserId != null ? tgUserId : "")
                    + "|" + (tgDisplayName != null ? tgDisplayName : "")
                    + "|" + (tgUsername != null ? tgUsername : "");

            FirebaseUser current = firebaseAuth.getCurrentUser();
            if (current != null && !current.isAnonymous()) {
                EveUserProfile existingProfile = getCachedProfile();
                if (isSessionMatchedForAccount(account) && org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(existingProfile)) {
                    if (callback != null) {
                        postSuccess(callback, existingProfile, new EveAuthCoordinator.SyncOutcome(
                                currentSyncState, existingProfile, 200, "/api/users/sync", "OK",
                                "Admin session active.", false, false));
                    }
                    return;
                }
                // Never leave a non-admin or cross-account Google session active on a Telegram account.
                org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
                tg.clearBoundEmailForAccount(account);
                try {
                    firebaseAuth.signOut();
                } catch (Throwable ignored) {
                }
                current = null;
            }

            if (current != null) {
                EveUserProfile existingProfile = cachedProfile;
                if (signature.equals(lastSyncedStudentSignature)
                        && currentSyncState == EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED
                        && existingProfile != null
                        && current.getUid().equals(existingProfile.uid)
                        && !existingProfile.eveId.isEmpty()) {
                    if (callback != null) {
                        postSuccess(callback, existingProfile, new EveAuthCoordinator.SyncOutcome(
                                EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, existingProfile, 200,
                                "/api/users/sync", "OK", "Profile already synchronized.", false, false));
                    }
                    return;
                }
                final FirebaseUser activeAnon = current;
                lastSyncedStudentSignature = signature;
                AuthCallback safeCb = callback != null ? callback : new AuthCallback() {
                    @Override
                    public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                        org.telegram.ui.eve.notifications.EveNotificationHelper.syncFcmTokenIfSignedIn();
                    }

                    @Override
                    public void onError(@NonNull String message, boolean accountDisabled) {
                        lastSyncedStudentSignature = "";
                    }
                };
                syncSessionWithBackend(activeAnon, tgDisplayName, safeCb);
                return;
            }

            firebaseAuth.signInAnonymously()
                    .addOnSuccessListener(ioExecutor, authResult -> {
                        FirebaseUser anon = authResult != null ? authResult.getUser() : null;
                        if (anon == null) {
                            lastSyncedStudentSignature = "";
                            if (callback != null) {
                                postError(callback, "Could not establish student session.", false);
                            }
                            return;
                        }
                        lastSyncedStudentSignature = signature;
                        AuthCallback safeCb = callback != null ? callback : new AuthCallback() {
                            @Override
                            public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                                org.telegram.ui.eve.notifications.EveNotificationHelper.syncFcmTokenIfSignedIn();
                            }

                            @Override
                            public void onError(@NonNull String message, boolean accountDisabled) {
                                lastSyncedStudentSignature = "";
                            }
                        };
                        completeLocalLoginAndStartSync(anon, tgDisplayName, safeCb);
                    })
                    .addOnFailureListener(ioExecutor, e -> {
                        lastSyncedStudentSignature = "";
                        FileLog.e("EveAuthManager: silent anonymous sign-in failed", e);
                        if (callback != null) {
                            postError(callback, mapFirebaseError(e), isDisabledError(e));
                        }
                    });
        });
    }

    public void ensureStudentToken(int account, boolean forceRefresh, @NonNull TokenCallback callback) {
        ioExecutor.execute(() -> {
            if (!EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
                mainHandler.post(() -> callback.onToken(null, "Active Telegram session required."));
                return;
            }
            ensureInitialized();
            FirebaseUser user = getCurrentUser();
            if (user != null && isSessionMatchedForAccount(account)) {
                user.getIdToken(forceRefresh)
                        .addOnSuccessListener(result -> {
                            String tok = result != null ? result.getToken() : null;
                            if (tok == null || tok.trim().isEmpty()) {
                                mainHandler.post(() -> callback.onToken(null, "Authentication token unavailable."));
                            } else {
                                mainHandler.post(() -> callback.onToken(tok, null));
                            }
                        })
                        .addOnFailureListener(e -> mainHandler.post(() -> callback.onToken(null, mapFirebaseError(e))));
                return;
            }
            ensureStudentSessionSilently(account, new AuthCallback() {
                @Override
                public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                    FirebaseUser ready = getCurrentUser();
                    if (ready == null) {
                        mainHandler.post(() -> callback.onToken(null, "Student session unavailable."));
                        return;
                    }
                    ready.getIdToken(forceRefresh)
                            .addOnSuccessListener(result -> mainHandler.post(() ->
                                    callback.onToken(result != null ? result.getToken() : null, null)))
                            .addOnFailureListener(e -> mainHandler.post(() -> callback.onToken(null, mapFirebaseError(e))));
                }

                @Override
                public void onError(@NonNull String message, boolean accountDisabled) {
                    mainHandler.post(() -> callback.onToken(null, message));
                }
            });
        });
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
        FirebaseUser user = getCurrentUser();
        if (user == null || !isSessionMatchedForAccount(UserConfig.selectedAccount)) {
            ensureStudentSessionSilently(UserConfig.selectedAccount, callback);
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
        if (!isSessionMatchedForAccount(UserConfig.selectedAccount)) {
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
        if (!isSessionMatchedForAccount(syncAccount)) {
            syncInFlight.set(false);
            postError(callback, "Active Telegram session is required.", false);
            return;
        }
        final EveUserProfile baseProfile = buildLocalProfile(user, overrideDisplayName);
        // Preserve any previously confirmed eveId while syncing so we never regress UI state.
        final EveUserProfile existing = cachedProfile;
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
        saveCachedProfile(workingProfile);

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
                        applySyncOutcome(outcome, callback);
                        return;
                    }
                    ioExecutor.execute(() -> {
                        if (!isSessionMatchedForAccount(syncAccount)) {
                            syncInFlight.set(false);
                            postError(callback, "Active Telegram account changed before sync completed.", false);
                            return;
                        }
                        EveTelegramSessionManager tgSession = EveTelegramSessionManager.getInstance();
                        String tgUserId = tgSession.getLinkedTelegramUserId(syncAccount);
                        String tgUsername = tgSession.getLinkedTelegramUsername(syncAccount);
                        String tgPhone = tgSession.getLinkedTelegramPhone(syncAccount);
                        String tgDisplayName = tgSession.getLinkedTelegramDisplayName(syncAccount);
                        String tgBio = tgSession.getLinkedTelegramBio(syncAccount);
                        EveAuthCoordinator.SyncOutcome outcome = EveAuthCoordinator.executeCloudSync(
                                backendClient, workingProfile, idToken,
                                tgUserId, tgUsername, tgPhone, tgDisplayName, tgBio);
                        if (outcome.state == EveAuthCoordinator.SyncState.AUTH_EXPIRED && allowRetryOn401) {
                            // One retry with another forced refresh in case of clock skew / key rotation.
                            runFreshTokenSync(user, overrideDisplayName, false, callback);
                            return;
                        }
                        syncInFlight.set(false);
                        applySyncOutcome(outcome, callback);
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
                    applySyncOutcome(outcome, callback);
                });
    }

    private void applySyncOutcome(@NonNull EveAuthCoordinator.SyncOutcome outcome, @NonNull AuthCallback callback) {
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
            saveCachedProfile(outcome.profile);
        } else if (outcome.state == EveAuthCoordinator.SyncState.AUTH_EXPIRED
                || outcome.state == EveAuthCoordinator.SyncState.ACCOUNT_DISABLED) {
            org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        }

        if (outcome.shouldQueueOfflineRetry) {
            queueConnectivityRetry();
        } else {
            unregisterConnectivityRetry();
        }

        notifyListeners(true, outcome.profile, outcome.state, outcome.message);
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
        org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        EveTelegramSessionManager.getInstance().clearBoundEmailForAccount(account);
        lastSyncedStudentSignature = "";
        signOut(context, () -> {
            if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(account)) {
                ensureStudentSessionSilently(account, null);
            }
            if (onComplete != null) {
                mainHandler.post(onComplete);
            }
        });
    }

    public void signOutForTelegramLogout(int account, @Nullable Runnable onComplete) {
        lastSyncedStudentSignature = "";
        EveTelegramSessionManager.getInstance().clearTelegramSessionState(account);
        signOut(ApplicationLoader.applicationContext, onComplete);
    }

    public void signOut(@Nullable Context context, @Nullable Runnable onComplete) {
        ensureInitialized();
        org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
        unregisterConnectivityRetry();
        pendingLinkCredential = null;
        pendingLinkEmail = null;
        lastSyncedStudentSignature = "";
        syncInFlight.set(false);
        clearCachedProfile();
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
                "",
                "General",
                "",
                created,
                now,
                lastSignIn,
                false
        );
    }

    private void saveCachedProfile(@NonNull EveUserProfile profile) {
        cachedProfile = profile;
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext != null) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_CACHED_PROFILE, profile.toJson().toString())
                    .apply();
        }
    }

    private void clearCachedProfile() {
        cachedProfile = null;
        try {
            EveLocalDiskCache.getInstance().clearAll();
        } catch (Throwable ignored) {
        }
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().clearCacheOnSignOut();
        } catch (Throwable ignored) {
        }
        try {
            org.telegram.ui.eve.admin.EveAdminRepository.getInstance().invalidateCache();
        } catch (Throwable ignored) {
        }
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext != null) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply();
        }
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
        ensureInitialized();
        FirebaseUser user = getCurrentUser();
        if (user == null || !isSessionMatchedForAccount(UserConfig.selectedAccount)) {
            if (EveTelegramSessionManager.getInstance().isRealMtprotoSession(UserConfig.selectedAccount)) {
                ensureStudentSessionSilently(UserConfig.selectedAccount, new AuthCallback() {
                    @Override
                    public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                        updateEveProfileFieldsInternal(updates, allowRetryOn401, callback);
                    }

                    @Override
                    public void onError(@NonNull String message, boolean accountDisabled) {
                        notifySimpleError(callback, message);
                    }
                });
                return;
            }
            notifySimpleError(callback, "Active Telegram session is required.");
            return;
        }
        user.getIdToken(!allowRetryOn401)
                .addOnSuccessListener(result -> {
                    String token = result != null ? result.getToken() : null;
                    if (token == null || token.trim().isEmpty()) {
                        if (allowRetryOn401) {
                            updateEveProfileFieldsInternal(updates, false, callback);
                            return;
                        }
                        notifySimpleError(callback, "Authentication token unavailable.");
                        return;
                    }
                    ioExecutor.execute(() -> {
                        try {
                            backendClient.updateUserProfile(token, updates);
                            EveUserProfile current = getCachedProfile();
                            if (current != null) {
                                EveUserProfile updated = current.withBackendSync(
                                        current.eveId,
                                        updates.has("displayName") ? updates.optString("displayName", current.displayName) : current.displayName,
                                        updates.has("username") ? updates.optString("username", current.username) : current.username,
                                        updates.has("category") ? updates.optString("category", current.category) : current.category,
                                        updates.has("bio") ? updates.optString("bio", current.bio) : current.bio,
                                        updates.has("dob") ? updates.optString("dob", current.dob) : current.dob,
                                        updates.has("phone") ? updates.optString("phone", current.phone) : current.phone,
                                        current.isAdmin,
                                        System.currentTimeMillis()
                                );
                                saveCachedProfile(updated);
                            }
                            mainHandler.post(() -> {
                                NotificationCenter.getInstance(UserConfig.selectedAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
                                NotificationCenter.getInstance(UserConfig.selectedAccount).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME);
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
                })
                .addOnFailureListener(e -> notifySimpleError(callback, mapFirebaseError(e)));
    }

    public void deleteEveAccount(@Nullable Activity activity, @Nullable SimpleCallback callback) {
        ensureInitialized();
        FirebaseUser user = getCurrentUser();
        if (user == null || !isSessionMatchedForAccount(UserConfig.selectedAccount)) {
            notifySimpleError(callback, "Please sign in to EVE for this account first.");
            return;
        }
        user.getIdToken(true)
                .addOnSuccessListener(result -> {
                    String token = result != null ? result.getToken() : null;
                    if (token == null || token.trim().isEmpty()) {
                        notifySimpleError(callback, "Authentication token unavailable.");
                        return;
                    }
                    ioExecutor.execute(() -> {
                        try {
                            backendClient.deleteAccount(token);
                            signOut(activity, () -> {
                                if (callback != null) {
                                    callback.onSuccess("EVE account deleted.");
                                }
                            });
                        } catch (Throwable t) {
                            String msg = t.getMessage() != null ? t.getMessage() : "Could not delete EVE account.";
                            notifySimpleError(callback, msg);
                        }
                    });
                })
                .addOnFailureListener(e -> notifySimpleError(callback, mapFirebaseError(e)));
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
