package org.telegram.ui.eve.admin;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.Utilities;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveLocalDiskCache;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shared transport, SWR cache, token acquisition, and invalidation core
 * used by EVE Admin domain repositories.
 */
final class EveAdminRepoCore {

    static final String PREFS_DASHBOARD_CACHE = "eve_admin_dashboard_cache";
    static final String PREFS_ADMIN_SWR = "eve_admin_swr_cache";
    static final String KEY_SNAPSHOT_PREFIX = "dashboard_snapshot_v2_";
    static final long DASHBOARD_STALE_AFTER_MS = 60_000L;
    private static final long TOKEN_REFRESH_MARGIN_MS = 120_000L;
    private static final long DEFAULT_TOKEN_TTL_MS = 45L * 60_000L;

    final EveBackendClient client;
    final ExecutorService executor = Executors.newFixedThreadPool(6);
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

    void runOnBackgroundQueue(Runnable task) {
        if (task == null) return;
        try {
            if (Utilities.globalQueue != null) {
                Utilities.globalQueue.postRunnable(task);
                return;
            }
        } catch (Throwable ignored) {
        }
        executor.execute(task);
    }

    void putSwrJson(String key, String raw) {
        if (key == null || raw == null) return;
        swrMemory.put(key, raw);
        Runnable writeTask = () -> {
            try {
                EveLocalDiskCache.getInstance().put("admin_" + key, raw);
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
            String disk = EveLocalDiskCache.getInstance().get("admin_" + key);
            if (disk != null && !disk.isEmpty()) {
                swrMemory.put(key, disk);
                return disk;
            }
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) return "";
            String legacy = ctx.getSharedPreferences(PREFS_ADMIN_SWR, Context.MODE_PRIVATE).getString(key, "");
            if (legacy != null && !legacy.isEmpty()) {
                swrMemory.put(key, legacy);
                EveLocalDiskCache.getInstance().put("admin_" + key, legacy);
                return legacy;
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
            EveLocalDiskCache.getInstance().invalidate("admin_" + key);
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
            EveLocalDiskCache.getInstance().invalidatePrefix("admin_" + prefix);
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
            EveLocalDiskCache.getInstance().invalidate("student_exam_tests_" + examId.trim());
        } else {
            invalidateSwrPrefix("tests_");
            invalidateSwrPrefix("topics_");
            EveLocalDiskCache.getInstance().invalidatePrefix("student_exam_tests_");
        }
        EveLocalDiskCache.getInstance().invalidate("student_catalog_v1");
        EveLocalDiskCache.getInstance().invalidatePrefix("student_leaderboard_");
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
        EveLocalDiskCache.getInstance().invalidate("student_banners_home");
        EveLocalDiskCache.getInstance().invalidate("student_polls_active");
        EveLocalDiskCache.getInstance().invalidate("student_broadcasts_all");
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
        EveLocalDiskCache.getInstance().invalidate("student_app_config");
        EveLocalDiskCache.getInstance().invalidatePrefix("student_leaderboard_");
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
            EveLocalDiskCache.getInstance().invalidatePrefix("admin_");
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
            EveLocalDiskCache.getInstance().invalidatePrefix("admin_");
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "invalidateCache disk clear failed", t);
        }
    }

    static SharedPreferences getCachePrefs() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return null;
            }
            return ctx.getSharedPreferences(PREFS_DASHBOARD_CACHE, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "getCachePrefs failed", t);
            return null;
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
            EveLocalDiskCache.getInstance().invalidatePrefix("admin_dashboard_");
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminRepository", "clearPersistedSnapshot failed", t);
        }
        SharedPreferences prefs = getCachePrefs();
        if (prefs == null) {
            return;
        }
        prefs.edit().clear().apply();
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
        executor.execute(() -> {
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
                }
            }
            if (!allowRetryOn401) {
                clearTokenCache();
            }
            user.getIdToken(!allowRetryOn401).addOnCompleteListener(executor, task -> {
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
                }
            });
        });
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
