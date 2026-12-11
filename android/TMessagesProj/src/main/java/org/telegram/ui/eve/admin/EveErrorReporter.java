package org.telegram.ui.eve.admin;

import android.content.Context;
import android.os.Build;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.GetTokenResult;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Central non-fatal error reporter for EVE Admin & Exam flows.
 * Logs locally via Telegram {@link FileLog}, redacts sensitive credentials/PII,
 * deduplicates/rate-limits repeated failures by signature, and queues reports
 * asynchronously to {@code POST /api/crashes}.
 */
public final class EveErrorReporter {

    public interface Transport {
        void send(@Nullable String bearerToken, @NonNull String jsonPayload) throws Exception;
    }

    private static final long DEDUPE_WINDOW_MS = 60_000L;
    private static final int MAX_REPORTS_PER_SESSION = 12;

    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._\\-~+/=]+");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE_PATTERN = Pattern.compile("\\+?[0-9][0-9\\-\\s]{8,15}[0-9]");
    private static final Pattern SECRET_KV_PATTERN = Pattern.compile("(?i)(token|password|secret|apikey|api_key|auth|cookie)\\s*[:=]\\s*[^\\s,;\"']+");

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EveErrorReporter");
        t.setDaemon(true);
        return t;
    });

    private static final ConcurrentHashMap<String, Long> LAST_SENT_BY_SIGNATURE = new ConcurrentHashMap<>();
    private static final AtomicInteger SESSION_REPORT_COUNT = new AtomicInteger(0);

    private static volatile Transport customTransport;
    private static volatile String lastReportedSignature = "";

    private static final Transport DEFAULT_TRANSPORT = (bearerToken, jsonPayload) -> {
        if (bearerToken == null || bearerToken.trim().isEmpty()) {
            return;
        }
        EveBackendClient.UrlConnectionTransport http = new EveBackendClient.UrlConnectionTransport();
        http.execute(
                "POST",
                EveBackendClient.DEFAULT_WORKER_BASE_URL + "/api/crashes",
                bearerToken,
                jsonPayload
        );
    };

    private EveErrorReporter() {
    }

    public static void report(@NonNull String screenTag, @NonNull String cause, @Nullable Throwable throwable) {
        String cleanScreen = cleanTag(screenTag, "UnknownScreen");
        String cleanCause = redactSensitiveData(cause != null ? cause.trim() : "");
        if (cleanCause.isEmpty()) {
            cleanCause = throwable != null && throwable.getMessage() != null
                    ? redactSensitiveData(throwable.getMessage())
                    : "Unexpected non-fatal error";
        }
        String exceptionClass = throwable != null
                ? throwable.getClass().getName()
                : "org.telegram.ui.eve.NonFatalError";

        logLocal(cleanScreen, cleanCause, throwable);

        if (isExpectedTransientBackendFailure(throwable)) {
            return;
        }

        long now = System.currentTimeMillis();
        String signature = buildSignature(cleanScreen, exceptionClass, cleanCause);
        if (!shouldSend(signature, now)) {
            return;
        }

        lastReportedSignature = signature;
        final String payload = buildCrashPayload(cleanScreen, exceptionClass, cleanCause, throwable);
        if (payload == null) {
            return;
        }

        Transport transport = customTransport;
        if (transport != null) {
            dispatchAsync(transport, true, payload);
        } else {
            dispatchAsync(DEFAULT_TRANSPORT, false, payload);
        }
    }

    public static void reportAsyncFailure(@NonNull String screenTag, @NonNull String operation, @Nullable String errorMessage, int httpStatus) {
        String cleanScreen = cleanTag(screenTag, "UnknownScreen");
        String cause = redactSensitiveData(operation + " failed (http=" + httpStatus + "): " + (errorMessage != null ? errorMessage : ""));
        if (shouldSuppressRemoteReportForStatus(httpStatus) || isMaintenanceAsyncFailure(httpStatus, errorMessage)) {
            logLocal(cleanScreen, cause, null);
            return;
        }
        report(screenTag, cause, null);
    }

    public static boolean shouldSuppressRemoteReportForStatus(int httpStatus) {
        return httpStatus <= 0
                || (httpStatus >= 400 && httpStatus < 500)
                || httpStatus == 502
                || httpStatus == 503
                || httpStatus == 504;
    }

    private static boolean isMaintenanceAsyncFailure(int httpStatus, @Nullable String errorMessage) {
        if (httpStatus != 503 || errorMessage == null) {
            return false;
        }
        return errorMessage.toLowerCase(Locale.US).contains("maintenance");
    }

    static boolean isExpectedTransientBackendFailure(@Nullable Throwable throwable) {
        Throwable cur = throwable;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (cur instanceof EveBackendClient.BackendException) {
                EveBackendClient.BackendException be = (EveBackendClient.BackendException) cur;
                if (be.maintenanceMode
                        || be.kind == EveBackendClient.ErrorKind.MAINTENANCE_MODE
                        || (be.httpStatus == 503 && ("MAINTENANCE_MODE".equalsIgnoreCase(be.serverCode)
                        || "MAINTENANCE_ACTIVE".equalsIgnoreCase(be.serverCode)))) {
                    return true;
                }
                return shouldSuppressRemoteReportForStatus(be.httpStatus);
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    static boolean shouldSend(@NonNull String signature, long nowMs) {
        if (SESSION_REPORT_COUNT.get() >= MAX_REPORTS_PER_SESSION) {
            return false;
        }
        Long previous = LAST_SENT_BY_SIGNATURE.get(signature);
        if (previous != null && (nowMs - previous) < DEDUPE_WINDOW_MS) {
            return false;
        }
        LAST_SENT_BY_SIGNATURE.put(signature, nowMs);
        if (SESSION_REPORT_COUNT.incrementAndGet() > MAX_REPORTS_PER_SESSION) {
            SESSION_REPORT_COUNT.set(MAX_REPORTS_PER_SESSION);
            return false;
        }
        return true;
    }

    @NonNull
    static String redactSensitiveData(@Nullable String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = BEARER_PATTERN.matcher(input).replaceAll("$1[REDACTED]");
        out = SECRET_KV_PATTERN.matcher(out).replaceAll("$1=[REDACTED]");
        out = EMAIL_PATTERN.matcher(out).replaceAll("[REDACTED_EMAIL]");
        out = PHONE_PATTERN.matcher(out).replaceAll("[REDACTED_PHONE]");
        return out;
    }

    static void setTransportForTest(@Nullable Transport transport) {
        customTransport = transport;
    }

    static void resetForTest() {
        LAST_SENT_BY_SIGNATURE.clear();
        SESSION_REPORT_COUNT.set(0);
        lastReportedSignature = "";
        customTransport = null;
    }

    @NonNull
    static String getLastReportedSignatureForTest() {
        return lastReportedSignature;
    }

    static int getReportedCountForTest() {
        return SESSION_REPORT_COUNT.get();
    }

    private static void dispatchAsync(@NonNull Transport transport, boolean skipAuthLookup, @NonNull String payload) {
        try {
            EXECUTOR.execute(() -> {
                try {
                    String token = skipAuthLookup ? null : resolveTokenQuietly();
                    transport.send(token, payload);
                } catch (Throwable sendErr) {
                    // Never escalate telemetry upload failure into a secondary error loop.
                    logLocal("EveErrorReporter", "upload skipped: " + sendErr.getClass().getSimpleName(), null);
                }
            });
        } catch (Throwable ignored) {
            // Single-thread executor rejection during process shutdown is safe to ignore.
        }
    }

    @Nullable
    private static String resolveTokenQuietly() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return null;
            }
            int account = org.telegram.messenger.UserConfig.selectedAccount;
            EveAuthManager auth = EveAuthManager.getInstance();
            if (auth.isFirebaseGoogleMatchedForAccount(account)) {
                FirebaseUser user = auth.getCurrentUser();
                if (user != null) {
                    Task<GetTokenResult> task = user.getIdToken(false);
                    GetTokenResult res = Tasks.await(task, 3, TimeUnit.SECONDS);
                    return res != null ? res.getToken() : null;
                }
            }
            return auth.getCachedStudentTokenSync(account);
        } catch (Throwable ignored) {
            // Uninitialized ApplicationLoader or missing session has no token to attach.
            return null;
        }
    }

    @Nullable
    private static String buildCrashPayload(
            @NonNull String screenTag,
            @NonNull String exceptionClass,
            @NonNull String cause,
            @Nullable Throwable throwable) {
        try {
            JSONObject obj = new JSONObject();
            String topFrame = resolveTopFrame(screenTag, throwable);
            obj.put("exception_class", truncate(exceptionClass, 180));
            obj.put("top_frame", truncate(topFrame, 450));
            obj.put("message", truncate("[" + screenTag + "] " + cause, 950));

            JSONArray frames = new JSONArray();
            if (throwable != null) {
                StringWriter sw = new StringWriter();
                throwable.printStackTrace(new PrintWriter(sw));
                String[] lines = redactSensitiveData(sw.toString()).split("\n");
                int max = Math.min(lines.length, 10);
                for (int i = 0; i < max; i++) {
                    frames.put(truncate(lines[i].trim(), 280));
                }
            } else {
                frames.put(topFrame);
            }
            obj.put("stack_frames", frames);
            obj.put("app_version_name", safeVersionName());
            obj.put("app_version_code", safeVersionCode());
            obj.put("android_sdk", Build.VERSION.SDK_INT);
            obj.put("device_model", truncate((Build.MANUFACTURER + " " + Build.MODEL).trim(), 80));
            obj.put("anr_or_exit_reason", "non_fatal_admin_report");
            obj.put("is_synthetic", false);
            return obj.toString();
        } catch (Throwable ignored) {
            // Non-fatal error payload serialization must never throw back to callers.
            return null;
        }
    }

    @NonNull
    private static String resolveTopFrame(@NonNull String screenTag, @Nullable Throwable throwable) {
        if (throwable != null) {
            StackTraceElement[] trace = throwable.getStackTrace();
            if (trace != null) {
                for (StackTraceElement el : trace) {
                    if (el != null && el.getClassName().contains("org.telegram.ui.eve")) {
                        return el.getClassName() + "." + el.getMethodName()
                                + "(" + el.getFileName() + ":" + el.getLineNumber() + ")";
                    }
                }
                if (trace.length > 0 && trace[0] != null) {
                    return trace[0].toString();
                }
            }
        }
        return "org.telegram.ui.eve." + screenTag;
    }

    private static void logLocal(@NonNull String screenTag, @NonNull String cause, @Nullable Throwable throwable) {
        try {
            if (throwable != null) {
                FileLog.e("[EVE:" + screenTag + "] " + cause, throwable);
            } else {
                FileLog.e("[EVE:" + screenTag + "] " + cause);
            }
        } catch (Throwable ignored) {
            // FileLog may be uninitialized in JVM/Robolectric unit tests.
        }
    }

    @NonNull
    private static String buildSignature(@NonNull String screenTag, @NonNull String exceptionClass, @NonNull String cause) {
        String shortCause = cause.toLowerCase(Locale.US);
        if (shortCause.length() > 80) {
            shortCause = shortCause.substring(0, 80);
        }
        return screenTag + ":" + exceptionClass + ":" + shortCause;
    }

    @NonNull
    private static String cleanTag(@Nullable String raw, @NonNull String fallback) {
        if (raw == null) return fallback;
        String clean = raw.trim();
        return clean.isEmpty() ? fallback : truncate(clean, 80);
    }

    @NonNull
    private static String truncate(@NonNull String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    @NonNull
    private static String safeVersionName() {
        try {
            return BuildConfig.BUILD_VERSION_STRING != null ? BuildConfig.BUILD_VERSION_STRING : "";
        } catch (Throwable ignored) {
            // BuildConfig fields unavailable outside Android packaging.
            return "";
        }
    }

    private static int safeVersionCode() {
        try {
            return BuildConfig.VERSION_NUM;
        } catch (Throwable ignored) {
            // BuildConfig fields unavailable outside Android packaging.
            return 0;
        }
    }
}
