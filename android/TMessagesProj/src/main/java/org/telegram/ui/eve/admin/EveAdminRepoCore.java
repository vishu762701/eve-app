package org.telegram.ui.eve.admin;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared transport, SQLite cache ({@link EveStorage}), token acquisition, and invalidation core
 * used by EVE Admin domain repositories.
 */
final class EveAdminRepoCore {

    static final long DASHBOARD_STALE_AFTER_MS = 60_000L;
    private static final long TOKEN_REFRESH_MARGIN_MS = 120_000L;
    private static final long DEFAULT_TOKEN_TTL_MS = 45L * 60_000L;

    final EveBackendClient client;
    // R22: Bounded pending-work queues prevent unbounded task heap growth on 3-4 GB devices.
    // Core threads time out when idle; overflow runs inline on bg threads (backpressure, zero loss)
    // and never runs heavy IO or crashes on Android's UI thread.
    private final AtomicInteger adminThreadSeq = new AtomicInteger(1);
    private final java.util.concurrent.atomic.AtomicLong adminRejectedCount = new java.util.concurrent.atomic.AtomicLong(0L);
    final ExecutorService executor = createBoundedExecutor("eve-admin-io-", 6, 64, adminThreadSeq, adminRejectedCount);
    // R18/R22: Dedicated bounded lane for slow official portal / device-fallback PDF downloads
    // so they never block Telegram's shared Utilities.globalQueue (draft persistence / SQLite cache).
    private final AtomicInteger downloadThreadSeq = new AtomicInteger(1);
    final java.util.concurrent.atomic.AtomicLong downloadRejectedCount = new java.util.concurrent.atomic.AtomicLong(0L);
    final ExecutorService downloadExecutor = createBoundedExecutor("eve-admin-dl-", 2, 16, downloadThreadSeq, downloadRejectedCount);

    private static ExecutorService createBoundedExecutor(
            String prefix,
            int threads,
            int queueCap,
            AtomicInteger seq,
            java.util.concurrent.atomic.AtomicLong rejectedCounter) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads, threads, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCap),
                r -> {
                    Thread t = new Thread(r, prefix + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    // R22: Never redirect rejected heavy tasks to Utilities.globalQueue or run inline on caller/UI threads.
                    rejectedCounter.incrementAndGet();
                    throw new java.util.concurrent.RejectedExecutionException(
                            prefix + " executor saturated (active=" + ex.getActiveCount()
                                    + ", queued=" + ex.getQueue().size() + ")");
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    final Handler mainHandler = new Handler(Looper.getMainLooper());
    final ConcurrentHashMap<String, String> swrMemory = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Object> parsedMemoryCache = new ConcurrentHashMap<>();
    volatile EveAdminModels.DashboardSnapshot cachedSnapshot;
    volatile long cachedSnapshotAtMs;
    private volatile String cachedToken = "";
    private volatile String cachedTokenUid = "";
    private volatile long cachedTokenExpiresAtMs = 0L;

    EveAdminRepoCore(EveBackendClient client) {
        this.client = client != null ? client : new EveBackendClient();
    }

    static boolean isMainThread() {
        try {
            Looper looper = Looper.myLooper();
            return looper != null && looper == Looper.getMainLooper();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean submitBoundedTask(
            ExecutorService pool,
            Runnable task,
            @Nullable Runnable onOverload,
            @Nullable Handler uiHandler) {
        if (task == null) return false;
        try {
            pool.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            if (onOverload != null) {
                if (isMainThread() || uiHandler == null) {
                    onOverload.run();
                } else {
                    uiHandler.post(onOverload);
                }
            }
            return false;
        }
    }

    void executeSafely(ExecutorService pool, Runnable task, @Nullable Runnable onOverload) {
        if (task == null) return;
        Runnable effectiveHandler = onOverload != null
                ? onOverload
                : () -> EveErrorReporter.report("EveAdminRepoCore",
                        "Bounded executor saturated (adminRejected=" + adminRejectedCount.get()
                                + ", downloadRejected=" + downloadRejectedCount.get() + ")", null);
        submitBoundedTask(pool, task, effectiveHandler, mainHandler);
    }

    void runOnBackgroundQueue(Runnable task) {
        runOnBackgroundQueue(task, null);
    }

    void runOnBackgroundQueue(Runnable task, @Nullable Runnable onOverload) {
        if (task == null) return;
        executeSafely(executor, task, onOverload);
    }

    void runDownloadTask(Runnable task) {
        runDownloadTask(task, null);
    }

    void runDownloadTask(Runnable task, @Nullable Runnable onOverload) {
        if (task == null) return;
        executeSafely(downloadExecutor, task, onOverload);
    }

    long getAdminRejectedCount() {
        return adminRejectedCount.get();
    }

    long getDownloadRejectedCount() {
        return downloadRejectedCount.get();
    }

    static EveStorage storage() {
        return EveStorage.getInstance(UserConfig.selectedAccount);
    }

    void putSwrJson(String key, String raw) {
        if (key == null || raw == null) return;
        swrMemory.put(key, raw);
        Runnable writeTask = () -> {
            try {
                storage().saveKvCache(EveStorage.KV_ADMIN_PREFIX + key, raw, true);
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminRepository", "putSwrJson failed for " + key, t);
            }
        };
        if (isMainThread()) {
            runOnBackgroundQueue(writeTask);
        } else {
            writeTask.run();
        }
    }

    String getSwrJson(String key) {
        if (key == null) return "";
        String mem = swrMemory.get(key);
        if (mem != null && !mem.isEmpty()) return mem;
        try {
            String disk = storage().loadKvCache(EveStorage.KV_ADMIN_PREFIX + key);
            if (!disk.isEmpty()) {
                swrMemory.put(key, disk);
                return disk;
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "getSwrJson failed for " + key, t);
        }
        return "";
    }

    void invalidateSwrKey(String key) {
        if (key == null) return;
        swrMemory.remove(key);
        removeParsedForSwrKey(key);
        try {
            storage().deleteKvCache(EveStorage.KV_ADMIN_PREFIX + key);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateSwrKey failed for " + key, t);
        }
    }

    private void removeParsedForSwrKey(String key) {
        if ("catalog_exams".equals(key) || "catalog_tests".equals(key)) {
            parsedMemoryCache.remove("parsed:catalog");
            if ("catalog_tests".equals(key)) {
                removeParsedByPrefix("parsed:tests:");
            }
        } else if ("app_config".equals(key)) {
            parsedMemoryCache.remove("parsed:app_config");
        } else {
            parsedMemoryCache.remove("parsed:" + key);
            if (key.startsWith("tests_")) {
                parsedMemoryCache.remove("parsed:tests:" + key.substring("tests_".length()));
            } else if (key.startsWith("topics_")) {
                parsedMemoryCache.remove("parsed:topics:" + key.substring("topics_".length()));
            } else if (key.startsWith("reports_")) {
                parsedMemoryCache.remove("parsed:reports:" + key.substring("reports_".length()));
            }
        }
    }

    private void removeParsedByPrefix(String parsedPrefix) {
        for (String k : parsedMemoryCache.keySet()) {
            if (k.startsWith(parsedPrefix)) {
                parsedMemoryCache.remove(k);
            }
        }
    }

    void invalidateSwrPrefix(String prefix) {
        if (prefix == null) return;
        for (String k : swrMemory.keySet()) {
            if (k.startsWith(prefix)) {
                swrMemory.remove(k);
                removeParsedForSwrKey(k);
            }
        }
        if ("tests_".equals(prefix)) {
            removeParsedByPrefix("parsed:tests:");
        } else if ("topics_".equals(prefix)) {
            removeParsedByPrefix("parsed:topics:");
        } else if ("reports_".equals(prefix)) {
            removeParsedByPrefix("parsed:reports:");
        }
        try {
            storage().deleteKvCacheByPrefix(EveStorage.KV_ADMIN_PREFIX + prefix);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateSwrPrefix failed for " + prefix, t);
        }
    }

    void markSnapshotStale() {
        EveAdminModels.DashboardSnapshot cur = cachedSnapshot;
        if (cur != null && (!cur.isFromCache || !cur.isStale)) {
            cachedSnapshot = cur.asCacheCopy(true);
        }
        cachedSnapshotAtMs = 0L;
    }

    void clearTokenCache() {
        cachedToken = "";
        cachedTokenUid = "";
        cachedTokenExpiresAtMs = 0L;
    }

    void invalidateExamAndTestCaches(String examId) {
        markSnapshotStale();
        invalidateSwrKey("catalog_exams");
        invalidateSwrKey("catalog_tests");
        invalidateSwrKey("exam_analytics");
        invalidateSwrKey("audit_log");
        if (examId != null && !examId.trim().isEmpty()) {
            invalidateSwrKey("tests_" + examId.trim());
            invalidateSwrKey("topics_" + examId.trim());
        } else {
            invalidateSwrPrefix("tests_");
            invalidateSwrPrefix("topics_");
        }
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().invalidateMemoryCachesOnAdminMutation(false);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateExamAndTestCaches cross-repo clear failed", t);
        }
    }

    void invalidateStudentDirectoryCaches() {
        markSnapshotStale();
        invalidateSwrKey("students_all_p1");
        invalidateSwrKey("audit_log");
    }

    void invalidateContentCaches() {
        markSnapshotStale();
        invalidateSwrKey("banners");
        invalidateSwrKey("polls");
        invalidateSwrKey("broadcasts");
        invalidateSwrPrefix("reports_");
        invalidateSwrKey("audit_log");
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().invalidateContentCachesOnAdminMutation();
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateContentCaches cross-repo clear failed", t);
        }
    }

    void invalidateConfigCaches() {
        markSnapshotStale();
        invalidateSwrKey("app_config");
        invalidateSwrKey("audit_log");
        try {
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().invalidateMemoryCachesOnAdminMutation(true);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateConfigCaches cross-repo clear failed", t);
        }
    }

    void invalidateMutationCaches() {
        markSnapshotStale();
        swrMemory.clear();
        parsedMemoryCache.clear();
        try {
            storage().deleteKvCacheByPrefix(EveStorage.KV_ADMIN_PREFIX);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateMutationCaches disk clear failed", t);
        }
    }

    void clearMemorySessionOnAccountSwitch() {
        cachedSnapshot = null;
        cachedSnapshotAtMs = 0L;
        swrMemory.clear();
        parsedMemoryCache.clear();
        clearTokenCache();
    }

    void clearAllCaches() {
        cachedSnapshot = null;
        cachedSnapshotAtMs = 0L;
        swrMemory.clear();
        parsedMemoryCache.clear();
        clearTokenCache();
        clearPersistedSnapshot();
        try {
            storage().deleteKvCacheByPrefix(EveStorage.KV_ADMIN_PREFIX);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateCache disk clear failed", t);
        }
    }

    static String resolveCurrentEmailScope() {
        try {
            EveUserProfile profile = EveAuthManager.getInstance().getCachedProfile();
            if (profile != null && profile.email != null && !profile.email.trim().isEmpty()) {
                return profile.email.trim().toLowerCase(Locale.US);
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "resolveCurrentEmailScope failed", t);
        }
        return "";
    }

    static void clearPersistedSnapshot() {
        try {
            storage().deleteKvCacheByPrefix("admin_dashboard_");
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "clearPersistedSnapshot failed", t);
        }
    }

    static EveBackendClient.BackendException unwrapBackendException(Throwable t, String fallbackEndpoint) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof EveBackendClient.BackendException) {
                return (EveBackendClient.BackendException) cur;
            }
            cur = cur.getCause();
        }
        return new EveBackendClient.BackendException(
                500,
                fallbackEndpoint,
                "ADMIN_LOAD_FAILED",
                EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR,
                t != null && t.getMessage() != null ? t.getMessage() : "Unable to load admin data."
        );
    }

    void withAdminToken(EveAdminRepository.ResultCallback<?> callback, EveAdminRepository.TokenWork work) {
        withAdminTokenInternal(callback, work, true);
    }

    private void withAdminTokenInternal(EveAdminRepository.ResultCallback<?> callback, EveAdminRepository.TokenWork work, boolean allowRetryOn401) {
        executeSafely(executor, () -> {
            FirebaseUser user = resolveFirebaseUser();
            if (user == null || user.isAnonymous()) {
                clearTokenCache();
                postError(callback, "Sign in with a verified EVE administrator account to access the Admin Control Center.", 401, "authUnauthenticated");
                return;
            }
            String uid = user.getUid();
            long now = System.currentTimeMillis();
            if (allowRetryOn401
                    && !cachedToken.isEmpty()
                    && uid.equals(cachedTokenUid)
                    && now < (cachedTokenExpiresAtMs - TOKEN_REFRESH_MARGIN_MS)) {
                final String memToken = cachedToken;
                try {
                    work.run(memToken);
                    return;
                } catch (EveBackendClient.BackendException e) {
                    if (e.unauthorized) {
                        clearTokenCache();
                        withAdminTokenInternal(callback, work, false);
                        return;
                    }
                    postError(callback, e.getMessage() != null ? e.getMessage() : "Admin operation failed.", e.httpStatus, formatBackendErrorContext(e));
                    return;
                } catch (Throwable t) {
                    EveBackendClient.BackendException wrapped = unwrapBackendException(t, "adminWork");
                    postError(callback, wrapped.getMessage() != null ? wrapped.getMessage() : "Admin operation failed.", wrapped.httpStatus, formatBackendErrorContext(wrapped));
                    return;
                }
            }
            if (!allowRetryOn401) {
                clearTokenCache();
            }
            final AtomicBoolean tokenHandled = new AtomicBoolean(false);
            final Runnable tokenTimeout = () -> {
                if (tokenHandled.compareAndSet(false, true)) {
                    clearTokenCache();
                    postError(callback, "Timed out refreshing admin session. Please try again.", 408, "authTokenTimeout");
                }
            };
            mainHandler.postDelayed(tokenTimeout, 15_000L);
            user.getIdToken(!allowRetryOn401).addOnCompleteListener(executor, task -> {
                if (!tokenHandled.compareAndSet(false, true)) {
                    return;
                }
                mainHandler.removeCallbacks(tokenTimeout);
                if (!task.isSuccessful() || task.getResult() == null || task.getResult().getToken() == null) {
                    if (allowRetryOn401) {
                        withAdminTokenInternal(callback, work, false);
                        return;
                    }
                    clearTokenCache();
                    postError(callback, "Unable to refresh Firebase admin credentials. Sign in again.", 401, "authTokenRefresh");
                    return;
                }
                final String token = task.getResult().getToken();
                long expMs = task.getResult().getExpirationTimestamp() * 1000L;
                cachedToken = token;
                cachedTokenUid = uid;
                cachedTokenExpiresAtMs = expMs > System.currentTimeMillis()
                        ? expMs
                        : (System.currentTimeMillis() + DEFAULT_TOKEN_TTL_MS);
                try {
                    work.run(token);
                } catch (EveBackendClient.BackendException e) {
                    if (e.unauthorized && allowRetryOn401) {
                        clearTokenCache();
                        withAdminTokenInternal(callback, work, false);
                        return;
                    }
                    postError(callback, e.getMessage() != null ? e.getMessage() : "Admin operation failed.", e.httpStatus, formatBackendErrorContext(e));
                } catch (Throwable t) {
                    EveBackendClient.BackendException wrapped = unwrapBackendException(t, "adminWork");
                    postError(callback, wrapped.getMessage() != null ? wrapped.getMessage() : "Admin operation failed.", wrapped.httpStatus, formatBackendErrorContext(wrapped));
                }
            });
        }, () -> postError(callback, "Admin service busy — please retry.", 429, "EXECUTOR_BUSY"));
    }

    <T> void postSuccess(EveAdminRepository.ResultCallback<T> callback, T value) {
        if (callback != null) {
            mainHandler.post(() -> callback.onSuccess(value));
        }
    }

    void postError(EveAdminRepository.ResultCallback<?> callback, String message, int httpStatus) {
        postError(callback, message, httpStatus, null);
    }

    void postError(EveAdminRepository.ResultCallback<?> callback, String message, int httpStatus, String operationContext) {
        String safeMessage = message != null ? message : "Admin error";
        String opTag = operationContext != null && !operationContext.trim().isEmpty()
                ? operationContext.trim()
                : "adminApi";
        EveErrorReporter.reportAsyncFailure("EveAdminRepository", opTag, safeMessage, httpStatus);
        if (callback != null) {
            mainHandler.post(() -> callback.onError(safeMessage, httpStatus));
        }
    }

    static String formatBackendErrorContext(EveBackendClient.BackendException e) {
        if (e == null) {
            return "adminApi";
        }
        String endpoint = e.endpoint != null ? e.endpoint.trim() : "";
        int queryIdx = endpoint.indexOf('?');
        if (queryIdx >= 0) {
            endpoint = endpoint.substring(0, queryIdx);
        }
        String serverCode = e.serverCode != null ? e.serverCode.trim() : "";
        if (!endpoint.isEmpty() && !serverCode.isEmpty()) {
            return endpoint + " (" + serverCode + ")";
        }
        if (!endpoint.isEmpty()) {
            return endpoint;
        }
        if (!serverCode.isEmpty()) {
            return serverCode;
        }
        return e.kind != null ? e.kind.name() : "adminApi";
    }

    private static FirebaseUser resolveFirebaseUser() {
        try {
            if (FirebaseApp.getApps(ApplicationLoader.applicationContext).isEmpty()) {
                return null;
            }
            if (!org.telegram.ui.eve.auth.EveAuthManager.getInstance().isFirebaseGoogleMatchedForAccount(org.telegram.messenger.UserConfig.selectedAccount)) {
                return null;
            }
            return FirebaseAuth.getInstance().getCurrentUser();
        } catch (Throwable ignored) {
            // FirebaseApp may not be initialized yet in JVM unit tests or early process startup.
            return null;
        }
    }

    static JSONObject buildQuestionPayload(
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic) {
        return buildQuestionPayloadFull(examId, questionText, optionA, optionB, optionC, optionD,
                correctAnswer, explanation, topic, false, 0, "", "", "", "", "", "", "");
    }

    static JSONObject buildQuestionPayloadFull(
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic,
            boolean isPyq,
            int pyqYear,
            String pyqPaper,
            String questionTextHi,
            String optionAHi,
            String optionBHi,
            String optionCHi,
            String optionDHi,
            String explanationHi) {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", examId);
            payload.put("questionText", questionText);
            payload.put("optionA", optionA);
            payload.put("optionB", optionB);
            payload.put("optionC", optionC);
            payload.put("optionD", optionD);
            payload.put("correctAnswer", correctAnswer != null ? correctAnswer.trim().toUpperCase(Locale.US) : "A");
            payload.put("explanation", explanation != null ? explanation : "");
            payload.put("topic", topic != null ? topic : "");
            payload.put("isPyq", isPyq);
            payload.put("pyqYear", isPyq && pyqYear > 0 ? pyqYear : 0);
            payload.put("pyqPaper", isPyq && pyqPaper != null ? pyqPaper.trim() : "");
            payload.put("questionTextHi", questionTextHi != null ? questionTextHi.trim() : "");
            payload.put("optionAHi", optionAHi != null ? optionAHi.trim() : "");
            payload.put("optionBHi", optionBHi != null ? optionBHi.trim() : "");
            payload.put("optionCHi", optionCHi != null ? optionCHi.trim() : "");
            payload.put("optionDHi", optionDHi != null ? optionDHi.trim() : "");
            payload.put("explanationHi", explanationHi != null ? explanationHi.trim() : "");
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String/JSONObject values cannot throw JSONException.
        }
        return payload;
    }

    static String encode(String value) {
        try {
            return URLEncoder.encode(value != null ? value : "", "UTF-8");
        } catch (UnsupportedEncodingException ignored) {
            // UTF-8 charset is guaranteed present on all Android and JVM runtimes.
            return value != null ? value : "";
        }
    }
}
