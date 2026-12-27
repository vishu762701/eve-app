package org.telegram.ui.eve.auth;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLException;

/**
 * HTTPS client for the existing EVE Cloudflare Worker (eve-backend) and D1 database (eve-database).
 * Sends Authorization: Bearer <firebase_id_token> and X-Eve-Client: 2 on every protected request:
 *   - POST /api/users/sync    -> idempotent D1 users upsert + EVE ID allocation
 *   - GET  /api/auth/me       -> verifies Firebase ID token and admin status
 *   - GET  /api/users/profile -> retrieves full persisted D1 user profile
 *
 * Captures safe diagnostics (HTTP status, endpoint path, network failure category, server error code)
 * without ever logging passwords, full Firebase ID tokens, or credentials.
 */
public final class EveBackendClient {

    public static final String DEFAULT_WORKER_BASE_URL = "https://eve-backend.anyqueairdrop.workers.dev";
    public static final String HEADER_EVE_CLIENT = "X-Eve-Client";
    public static final String HEADER_EVE_SESSION_INSTANCE = "X-Eve-Session-Instance";
    public static final String EVE_CLIENT_VERSION = "3";

    public static String resolveMediaUrl(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            return trimmed;
        }
        if (trimmed.startsWith("/")) {
            return DEFAULT_WORKER_BASE_URL + trimmed;
        }
        return "";
    }
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    static {
        try {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "12");
        } catch (Throwable ignored) {
        }
    }

    public enum ErrorKind {
        UNAUTHORIZED,
        ACCOUNT_DISABLED,
        UPGRADE_REQUIRED,
        SESSION_CONFLICT,
        MAINTENANCE_MODE,
        NETWORK_OFFLINE,
        NETWORK_TIMEOUT,
        TLS_ERROR,
        D1_OR_SERVER_ERROR,
        RATE_LIMITED,
        CLIENT_BAD_REQUEST,
        INVALID_RESPONSE
    }

    public interface MaintenanceSignalListener {
        void onMaintenanceDetected(String message);
    }

    public interface MaintenanceSignalObserver {
        void onMaintenanceSignal(MaintenanceSignal signal);
    }

    public static final class MaintenanceSignal {
        public final String message;
        public final String eta;
        public final long endAt;
        public final long serverNow;
        public final String bannerType;
        public final String maintenanceTimerStyle;
        public final long receivedElapsedMs;

        public MaintenanceSignal(
                String message,
                String eta,
                long endAt,
                long serverNow,
                String bannerType,
                String maintenanceTimerStyle,
                long receivedElapsedMs) {
            this.message = message != null ? message : "";
            this.eta = eta != null ? eta.trim() : "";
            this.endAt = Math.max(0L, endAt);
            this.serverNow = Math.max(0L, serverNow);
            this.bannerType = "warning".equalsIgnoreCase(bannerType) ? "warning" : "info";
            this.maintenanceTimerStyle = normalizeMaintenanceTimerStyle(maintenanceTimerStyle);
            this.receivedElapsedMs = receivedElapsedMs;
        }
    }

    private static volatile MaintenanceSignalListener maintenanceSignalListener;
    private static volatile MaintenanceSignalObserver maintenanceSignalObserver;
    private static volatile MaintenanceSignal lastMaintenanceSignal;

    public static void setMaintenanceSignalListener(MaintenanceSignalListener listener) {
        maintenanceSignalListener = listener;
    }

    public static void setMaintenanceSignalObserver(MaintenanceSignalObserver observer) {
        maintenanceSignalObserver = observer;
    }

    public static MaintenanceSignal getLastMaintenanceSignal() {
        return lastMaintenanceSignal;
    }

    public static void clearLastMaintenanceSignal() {
        lastMaintenanceSignal = null;
    }

    public static String normalizeMaintenanceTimerStyle(String raw) {
        if (raw == null) return "minimal_bold";
        String clean = raw.trim().toLowerCase(java.util.Locale.US);
        switch (clean) {
            case "digital_units":
            case "split_columns":
            case "compact_inline":
            case "soft_pill":
                return clean;
            case "minimal_bold":
            default:
                return "minimal_bold";
        }
    }

    public static final class AppConfigResult {
        public final boolean maintenanceMode;
        public final String maintenanceMessage;
        public final String maintenanceEta;
        public final long maintenanceStartAt;
        public final long maintenanceEndAt;
        public final String maintenanceBannerType;
        public final String maintenanceTimerStyle;
        public final boolean maintenanceAdminBypass;
        public final String maintenanceAvatarUrl;
        public final String maintenanceAvatarEmoji;
        public final java.util.List<String> maintenanceAvatarPool;
        public final long serverTime;
        public final long clockOffsetMs;
        public final boolean hasClockOffset;
        public final long fetchedElapsedMs;
        public final int minSupportedVersionCode;
        public final int latestVersionCode;
        public final String updateUrl;
        public final String updateMessage;
        public final String defaultPublishMode;
        public final String announcementChannelName;
        public final String announcementChannelAvatarUrl;
        public final String announcementChannelAvatarEmoji;
        public final String officialTelegramChannelUsername;
        public final String officialTelegramSupportUsername;
        public final String aiProvider;
        public final String aiModel;
        public final org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme;
        public final boolean showLeaderboardRankDelta;
        public final boolean bannersDisabled;
        public final boolean popupsDisabled;
        public final String telegramAuthBotUsername;
        public final String telegramAuthWebAppUrl;

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                int minSupportedVersionCode,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl) {
            this(maintenanceMode, maintenanceMessage, minSupportedVersionCode, defaultPublishMode,
                    announcementChannelName, announcementChannelAvatarUrl, "", "", "auto", "", "");
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                int minSupportedVersionCode,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername) {
            this(maintenanceMode, maintenanceMessage, minSupportedVersionCode, defaultPublishMode,
                    announcementChannelName, announcementChannelAvatarUrl,
                    officialTelegramChannelUsername, officialTelegramSupportUsername, "auto", "", "");
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                int minSupportedVersionCode,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel) {
            this(maintenanceMode, maintenanceMessage, minSupportedVersionCode, defaultPublishMode,
                    announcementChannelName, announcementChannelAvatarUrl,
                    officialTelegramChannelUsername, officialTelegramSupportUsername, aiProvider, aiModel, "");
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                int minSupportedVersionCode,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String announcementChannelAvatarEmoji) {
            this(maintenanceMode, maintenanceMessage, "", 0L, 0L, "info", true,
                    minSupportedVersionCode, Math.max(1, minSupportedVersionCode), "", "",
                    defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel);
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY);
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, "", "");
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, maintenanceAvatarUrl, maintenanceAvatarEmoji, 0L);
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                long serverTime) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, maintenanceAvatarUrl, maintenanceAvatarEmoji, serverTime,
                    "minimal_bold");
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                long serverTime,
                String maintenanceTimerStyle) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, maintenanceAvatarUrl, maintenanceAvatarEmoji,
                    null, serverTime, computeClockOffsetMs(serverTime, System.currentTimeMillis()),
                    serverTime > 0L, android.os.SystemClock.elapsedRealtime(), maintenanceTimerStyle);
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                java.util.List<String> maintenanceAvatarPool,
                long serverTime,
                long clockOffsetMs,
                boolean hasClockOffset,
                long fetchedElapsedMs,
                String maintenanceTimerStyle) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, maintenanceAvatarUrl, maintenanceAvatarEmoji,
                    maintenanceAvatarPool, serverTime, clockOffsetMs, hasClockOffset, fetchedElapsedMs,
                    maintenanceTimerStyle, true);
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                java.util.List<String> maintenanceAvatarPool,
                long serverTime,
                long clockOffsetMs,
                boolean hasClockOffset,
                long fetchedElapsedMs,
                String maintenanceTimerStyle,
                boolean showLeaderboardRankDelta) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, maintenanceAvatarUrl, maintenanceAvatarEmoji,
                    maintenanceAvatarPool, serverTime, clockOffsetMs, hasClockOffset, fetchedElapsedMs,
                    maintenanceTimerStyle, showLeaderboardRankDelta, false, false);
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                java.util.List<String> maintenanceAvatarPool,
                long serverTime,
                long clockOffsetMs,
                boolean hasClockOffset,
                long fetchedElapsedMs,
                String maintenanceTimerStyle,
                boolean showLeaderboardRankDelta,
                boolean bannersDisabled,
                boolean popupsDisabled) {
            this(maintenanceMode, maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, minSupportedVersionCode, latestVersionCode,
                    updateUrl, updateMessage, defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl,
                    announcementChannelAvatarEmoji, officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, leaderboardTheme, maintenanceAvatarUrl, maintenanceAvatarEmoji,
                    maintenanceAvatarPool, serverTime, clockOffsetMs, hasClockOffset, fetchedElapsedMs,
                    maintenanceTimerStyle, showLeaderboardRankDelta, bannersDisabled, popupsDisabled, "", "");
        }

        public AppConfigResult(
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                java.util.List<String> maintenanceAvatarPool,
                long serverTime,
                long clockOffsetMs,
                boolean hasClockOffset,
                long fetchedElapsedMs,
                String maintenanceTimerStyle,
                boolean showLeaderboardRankDelta,
                boolean bannersDisabled,
                boolean popupsDisabled,
                String telegramAuthBotUsername,
                String telegramAuthWebAppUrl) {
            this.maintenanceMode = maintenanceMode;
            this.maintenanceMessage = maintenanceMessage != null ? maintenanceMessage : "";
            this.maintenanceEta = maintenanceEta != null ? etaTrimStatic(maintenanceEta) : "";
            this.maintenanceStartAt = Math.max(0L, maintenanceStartAt);
            this.maintenanceEndAt = Math.max(0L, maintenanceEndAt);
            this.maintenanceBannerType = "warning".equalsIgnoreCase(maintenanceBannerType) ? "warning" : "info";
            this.maintenanceTimerStyle = normalizeMaintenanceTimerStyle(maintenanceTimerStyle);
            this.maintenanceAdminBypass = maintenanceAdminBypass;
            this.maintenanceAvatarUrl = maintenanceAvatarUrl != null ? maintenanceAvatarUrl.trim() : "";
            String cleanSingleEmoji = maintenanceAvatarEmoji != null ? maintenanceAvatarEmoji.trim() : "";
            this.maintenanceAvatarPool = normalizeMaintenanceAvatarPool(maintenanceAvatarPool, cleanSingleEmoji);
            this.maintenanceAvatarEmoji = !cleanSingleEmoji.isEmpty()
                    ? cleanSingleEmoji
                    : (!this.maintenanceAvatarPool.isEmpty() ? this.maintenanceAvatarPool.get(0) : "");
            this.serverTime = serverTime > 0L ? serverTime : System.currentTimeMillis();
            this.clockOffsetMs = hasClockOffset ? clockOffsetMs : 0L;
            this.hasClockOffset = hasClockOffset;
            this.fetchedElapsedMs = fetchedElapsedMs > 0L ? fetchedElapsedMs : android.os.SystemClock.elapsedRealtime();
            this.minSupportedVersionCode = minSupportedVersionCode;
            this.latestVersionCode = Math.max(Math.max(1, minSupportedVersionCode), latestVersionCode);
            this.updateUrl = updateUrl != null ? updateUrl.trim() : "";
            this.updateMessage = updateMessage != null ? updateMessage.trim() : "";
            this.defaultPublishMode = defaultPublishMode != null && !defaultPublishMode.isEmpty() ? defaultPublishMode : "draft";
            this.announcementChannelName = announcementChannelName != null && !announcementChannelName.trim().isEmpty()
                    ? announcementChannelName.trim() : "Announcements";
            this.announcementChannelAvatarUrl = announcementChannelAvatarUrl != null ? announcementChannelAvatarUrl.trim() : "";
            this.announcementChannelAvatarEmoji = announcementChannelAvatarEmoji != null ? announcementChannelAvatarEmoji.trim() : "";
            this.officialTelegramChannelUsername = officialTelegramChannelUsername != null ? officialTelegramChannelUsername.trim() : "";
            this.officialTelegramSupportUsername = officialTelegramSupportUsername != null ? officialTelegramSupportUsername.trim() : "";
            this.aiProvider = "gemini";
            this.aiModel = aiModel != null ? aiModel.trim() : "";
            this.leaderboardTheme = leaderboardTheme != null
                    ? leaderboardTheme
                    : org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY;
            this.showLeaderboardRankDelta = showLeaderboardRankDelta;
            this.bannersDisabled = bannersDisabled;
            this.popupsDisabled = popupsDisabled;
            String cleanBot = telegramAuthBotUsername != null ? telegramAuthBotUsername.trim().replaceFirst("^@+", "") : "";
            this.telegramAuthBotUsername = cleanBot;
            String cleanWebApp = telegramAuthWebAppUrl != null ? telegramAuthWebAppUrl.trim() : "";
            this.telegramAuthWebAppUrl = cleanWebApp.startsWith("https://") ? cleanWebApp : "";
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("maintenanceMode", maintenanceMode);
                obj.put("maintenanceMessage", maintenanceMessage);
                obj.put("maintenanceEta", maintenanceEta);
                obj.put("maintenanceStartAt", maintenanceStartAt);
                obj.put("maintenanceEndAt", maintenanceEndAt);
                obj.put("maintenanceBannerType", maintenanceBannerType);
                obj.put("maintenanceTimerStyle", maintenanceTimerStyle);
                obj.put("maintenanceAdminBypass", maintenanceAdminBypass);
                obj.put("maintenanceAvatarUrl", maintenanceAvatarUrl);
                obj.put("maintenanceAvatarEmoji", maintenanceAvatarEmoji);
                JSONArray poolArr = new JSONArray();
                for (String item : maintenanceAvatarPool) {
                    poolArr.put(item);
                }
                obj.put("maintenanceAvatarPool", poolArr);
                obj.put("serverTime", serverTime);
                if (hasClockOffset) {
                    obj.put("clockOffsetMs", clockOffsetMs);
                }
                obj.put("minSupportedVersionCode", minSupportedVersionCode);
                obj.put("latestVersionCode", latestVersionCode);
                obj.put("updateUrl", updateUrl);
                obj.put("updateMessage", updateMessage);
                obj.put("defaultPublishMode", defaultPublishMode);
                obj.put("announcementChannelName", announcementChannelName);
                obj.put("announcementChannelAvatarUrl", announcementChannelAvatarUrl);
                obj.put("announcementChannelAvatarEmoji", announcementChannelAvatarEmoji);
                obj.put("officialTelegramChannelUsername", officialTelegramChannelUsername);
                obj.put("officialTelegramSupportUsername", officialTelegramSupportUsername);
                obj.put("aiProvider", aiProvider);
                obj.put("aiModel", aiModel);
                obj.put("leaderboardTheme", leaderboardTheme.toJson());
                obj.put("showLeaderboardRankDelta", showLeaderboardRankDelta);
                obj.put("bannersDisabled", bannersDisabled);
                obj.put("popupsDisabled", popupsDisabled);
                obj.put("telegramAuthBotUsername", telegramAuthBotUsername);
                obj.put("telegramAuthWebAppUrl", telegramAuthWebAppUrl);
            } catch (JSONException ignored) {
            }
            return obj;
        }

        public long getAuthoritativeNowMs() {
            return getAuthoritativeNowMs(android.os.SystemClock.elapsedRealtime());
        }

        public long getAuthoritativeNowMs(long currentElapsedMs) {
            long delta = Math.max(0L, currentElapsedMs - fetchedElapsedMs);
            return serverTime + delta;
        }

        public static AppConfigResult withMaintenanceSignal(AppConfigResult prev, MaintenanceSignal signal) {
            if (signal == null) {
                return prev;
            }
            AppConfigResult base = prev != null
                    ? prev
                    : new AppConfigResult(false, "", 1, "draft", "Announcements", "", "", "", "gemini", "", "");
            long effectiveServerNow = signal.serverNow > 0L ? signal.serverNow : base.serverTime;
            boolean hasOffset = signal.serverNow > 0L || base.hasClockOffset;
            long offsetMs = signal.serverNow > 0L
                    ? computeClockOffsetMs(signal.serverNow, System.currentTimeMillis())
                    : base.clockOffsetMs;
            long effectiveElapsed = signal.serverNow > 0L ? signal.receivedElapsedMs : base.fetchedElapsedMs;
            return new AppConfigResult(
                    true,
                    !signal.message.isEmpty() ? signal.message : base.maintenanceMessage,
                    !signal.eta.isEmpty() ? signal.eta : base.maintenanceEta,
                    base.maintenanceStartAt,
                    signal.endAt > 0L ? signal.endAt : base.maintenanceEndAt,
                    signal.bannerType,
                    base.maintenanceAdminBypass,
                    base.minSupportedVersionCode,
                    base.latestVersionCode,
                    base.updateUrl,
                    base.updateMessage,
                    base.defaultPublishMode,
                    base.announcementChannelName,
                    base.announcementChannelAvatarUrl,
                    base.announcementChannelAvatarEmoji,
                    base.officialTelegramChannelUsername,
                    base.officialTelegramSupportUsername,
                    base.aiProvider,
                    base.aiModel,
                    base.leaderboardTheme,
                    base.maintenanceAvatarUrl,
                    base.maintenanceAvatarEmoji,
                    base.maintenanceAvatarPool,
                    effectiveServerNow,
                    offsetMs,
                    hasOffset,
                    effectiveElapsed,
                    signal.maintenanceTimerStyle,
                    base.showLeaderboardRankDelta,
                    base.bannersDisabled,
                    base.popupsDisabled,
                    base.telegramAuthBotUsername,
                    base.telegramAuthWebAppUrl);
        }

        private static String etaTrimStatic(String s) {
            return s != null ? s.trim() : "";
        }

        public static long computeClockOffsetMs(long serverTimeMs, long deviceWallNowMs) {
            return serverTimeMs > 0L ? (serverTimeMs - deviceWallNowMs) : 0L;
        }

        public static java.util.List<String> normalizeMaintenanceAvatarPool(
                java.util.List<String> rawPool,
                String fallbackSingleEmoji) {
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            if (rawPool != null) {
                for (String item : rawPool) {
                    if (out.size() >= 20) break;
                    if (item == null) continue;
                    String trimmed = item.trim();
                    if (!trimmed.isEmpty() && seen.add(trimmed)) {
                        out.add(trimmed);
                    }
                }
                return java.util.Collections.unmodifiableList(out);
            }
            if (fallbackSingleEmoji != null) {
                String trimmed = fallbackSingleEmoji.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
            return java.util.Collections.unmodifiableList(out);
        }

        private static java.util.List<String> parsePoolArray(JSONArray arr, boolean hasPoolKey, String fallbackSingleEmoji) {
            if (arr != null) {
                java.util.ArrayList<String> list = new java.util.ArrayList<>(arr.length());
                for (int i = 0; i < arr.length(); i++) {
                    String v = arr.optString(i, "");
                    if (v != null && !v.trim().isEmpty()) {
                        list.add(v.trim());
                    }
                }
                return normalizeMaintenanceAvatarPool(list, fallbackSingleEmoji);
            }
            if (hasPoolKey) {
                return java.util.Collections.emptyList();
            }
            return normalizeMaintenanceAvatarPool(null, fallbackSingleEmoji);
        }

        public static AppConfigResult fromJson(JSONObject data) {
            return fromJson(data, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime());
        }

        public static AppConfigResult fromJson(JSONObject data, long currentWallMs, long currentElapsedMs) {
            if (data == null) {
                return new AppConfigResult(false, "", 1, "draft", "Announcements", "", "", "", "gemini", "", "");
            }
            boolean maint = data.has("maintenanceMode")
                    ? data.optBoolean("maintenanceMode", false)
                    : data.optBoolean("maintenance_mode", false);
            String msg = optCleanString(data, "maintenanceMessage",
                    optCleanString(data, "maintenance_message",
                            "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly."));
            String eta = optCleanString(data, "maintenanceEta", optCleanString(data, "maintenance_eta", ""));
            long startAt = data.has("maintenanceStartAt")
                    ? data.optLong("maintenanceStartAt", 0L)
                    : data.optLong("maintenance_start_at", 0L);
            long endAt = data.has("maintenanceEndAt")
                    ? data.optLong("maintenanceEndAt", 0L)
                    : data.optLong("maintenance_end_at", 0L);
            String bannerType = optCleanString(data, "maintenanceBannerType",
                    optCleanString(data, "maintenance_banner_type", "info"));
            boolean adminBypass = data.has("maintenanceAdminBypass")
                    ? data.optBoolean("maintenanceAdminBypass", true)
                    : data.optBoolean("maintenance_admin_bypass", true);
            int minVer = data.has("minSupportedVersionCode")
                    ? data.optInt("minSupportedVersionCode", 1)
                    : data.optInt("minimum_supported_version_code", 1);
            int latestVer = data.has("latestVersionCode")
                    ? data.optInt("latestVersionCode", Math.max(1, minVer))
                    : data.optInt("latest_version_code", Math.max(1, minVer));
            String updUrl = optCleanString(data, "updateUrl", optCleanString(data, "update_url", ""));
            String updMsg = optCleanString(data, "updateMessage", optCleanString(data, "update_message", ""));
            String pub = optCleanString(data, "defaultPublishMode",
                    optCleanString(data, "default_publish_mode", "draft"));
            String chName = optCleanString(data, "announcementChannelName",
                    optCleanString(data, "announcement_channel_name", "Announcements"));
            String chAvatar = optCleanString(data, "announcementChannelAvatarUrl",
                    optCleanString(data, "announcement_channel_avatar_url", ""));
            String chAvatarEmoji = optCleanString(data, "announcementChannelAvatarEmoji",
                    optCleanString(data, "announcement_channel_avatar_emoji", ""));
            String tgChannel = optCleanString(data, "officialTelegramChannelUsername",
                    optCleanString(data, "official_telegram_channel_username", ""));
            String tgSupport = optCleanString(data, "officialTelegramSupportUsername",
                    optCleanString(data, "official_telegram_support_username", ""));
            String aiProvider = optCleanString(data, "aiProvider",
                    optCleanString(data, "ai_provider", "gemini"));
            String aiModel = optCleanString(data, "aiModel",
                    optCleanString(data, "ai_model", ""));
            JSONObject lbThemeObj = data.optJSONObject("leaderboardTheme");
            if (lbThemeObj == null) {
                lbThemeObj = data.optJSONObject("leaderboard_theme");
            }
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme lbTheme =
                    org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.fromJson(lbThemeObj);
            String maintAvatarUrl = optCleanString(data, "maintenanceAvatarUrl",
                    optCleanString(data, "maintenance_avatar_url", ""));
            String maintAvatarEmoji = optCleanString(data, "maintenanceAvatarEmoji",
                    optCleanString(data, "maintenance_avatar_emoji", ""));
            boolean hasPoolKey = data.has("maintenanceAvatarPool") || data.has("maintenance_avatar_pool");
            JSONArray poolArr = data.optJSONArray("maintenanceAvatarPool");
            if (poolArr == null) {
                poolArr = data.optJSONArray("maintenance_avatar_pool");
            }
            java.util.List<String> maintPool = parsePoolArray(poolArr, hasPoolKey, maintAvatarEmoji);
            if (maintAvatarEmoji.isEmpty() && !maintPool.isEmpty()) {
                maintAvatarEmoji = maintPool.get(0);
            }
            String maintTimerStyle = optCleanString(data, "maintenanceTimerStyle",
                    optCleanString(data, "maintenance_timer_style", "minimal_bold"));
            long rawServerTime = data.has("serverTime")
                    ? data.optLong("serverTime", 0L)
                    : data.optLong("server_time", 0L);
            boolean hasClockOffset = data.has("clockOffsetMs") || rawServerTime > 0L;
            long clockOffsetMs;
            long effectiveServerTime;
            if (data.has("clockOffsetMs")) {
                clockOffsetMs = data.optLong("clockOffsetMs", 0L);
                effectiveServerTime = currentWallMs + clockOffsetMs;
            } else if (rawServerTime > 0L) {
                clockOffsetMs = rawServerTime - currentWallMs;
                effectiveServerTime = rawServerTime;
            } else {
                clockOffsetMs = 0L;
                effectiveServerTime = currentWallMs;
            }
            boolean showRankDelta = data.has("showLeaderboardRankDelta")
                    ? data.optBoolean("showLeaderboardRankDelta", true)
                    : (data.has("show_leaderboard_rank_delta") ? data.optInt("show_leaderboard_rank_delta", 1) != 0 : true);
            boolean bannersDisabled = data.has("bannersDisabled")
                    ? data.optBoolean("bannersDisabled", false)
                    : (data.has("banners_disabled") && (data.optBoolean("banners_disabled", false) || data.optInt("banners_disabled", 0) == 1));
            boolean popupsDisabled = data.has("popupsDisabled")
                    ? data.optBoolean("popupsDisabled", false)
                    : (data.has("popups_disabled") && (data.optBoolean("popups_disabled", false) || data.optInt("popups_disabled", 0) == 1));
            String tgAuthBotUsername = optCleanString(data, "telegramAuthBotUsername",
                    optCleanString(data, "telegram_auth_bot_username", ""));
            String tgAuthWebAppUrl = optCleanString(data, "telegramAuthWebAppUrl",
                    optCleanString(data, "telegram_auth_webapp_url", ""));
            return new AppConfigResult(maint, msg, eta, startAt, endAt, bannerType, adminBypass,
                    minVer, latestVer, updUrl, updMsg, pub, chName, chAvatar, chAvatarEmoji,
                    tgChannel, tgSupport, aiProvider, aiModel, lbTheme, maintAvatarUrl, maintAvatarEmoji,
                    maintPool, effectiveServerTime, clockOffsetMs, hasClockOffset, currentElapsedMs, maintTimerStyle,
                    showRankDelta, bannersDisabled, popupsDisabled, tgAuthBotUsername, tgAuthWebAppUrl);
        }
    }

    public interface HttpTransport {
        HttpResponse execute(String method, String url, String bearerToken, String jsonBody) throws IOException;

        default HttpResponse execute(
                String method,
                String url,
                String bearerToken,
                String jsonBody,
                String sessionInstanceId) throws IOException {
            return execute(method, url, bearerToken, jsonBody);
        }
    }

    public static byte[] executeBinaryGet(String urlString, String bearerToken) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty(HEADER_EVE_CLIENT, EVE_CLIENT_VERSION);
            if (bearerToken != null && !bearerToken.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("Asset download failed with HTTP " + code);
            }
            String encoding = conn.getContentEncoding();
            InputStream rawStream = conn.getInputStream();
            InputStream effectiveStream = (encoding != null && encoding.toLowerCase(java.util.Locale.US).contains("gzip"))
                    ? new GZIPInputStream(rawStream)
                    : rawStream;
            try (InputStream is = effectiveStream;
                 java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 2 * 1024 * 1024) {
                        throw new IOException("Asset exceeds 2MB safety cap.");
                    }
                }
                return bos.toByteArray();
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public static final class HttpResponse {
        public final int statusCode;
        public final String body;
        public final long retryAfterMs;

        public HttpResponse(int statusCode, String body) {
            this(statusCode, body, 0L);
        }

        public HttpResponse(int statusCode, String body, long retryAfterMs) {
            this.statusCode = statusCode;
            this.body = body != null ? body : "";
            this.retryAfterMs = Math.max(0L, retryAfterMs);
        }
    }

    public static long parseRetryAfterMs(String rawHeader) {
        if (rawHeader == null) {
            return 0L;
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty()) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(trimmed);
            if (seconds <= 0L) {
                return 0L;
            }
            return Math.min(3_600_000L, seconds * 1_000L);
        } catch (NumberFormatException ignored) {
        }
        try {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US);
            fmt.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
            java.util.Date parsed = fmt.parse(trimmed);
            if (parsed != null) {
                long delta = parsed.getTime() - System.currentTimeMillis();
                return Math.max(0L, Math.min(3_600_000L, delta));
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    public static final class BackendException extends Exception {
        public final int httpStatus;
        public final String endpoint;
        public final String serverCode;
        public final ErrorKind kind;
        public final boolean accountDisabled;
        public final boolean unauthorized;
        public final boolean maintenanceMode;
        public final String maintenanceMessage;
        public final boolean networkError;
        public final String rawErrorBody;
        public final long retryAfterMs;

        public BackendException(
                int httpStatus,
                String endpoint,
                String serverCode,
                ErrorKind kind,
                String message) {
            this(httpStatus, endpoint, serverCode, kind, message, "", "", 0L);
        }

        public BackendException(
                int httpStatus,
                String endpoint,
                String serverCode,
                ErrorKind kind,
                String message,
                String maintenanceMessage) {
            this(httpStatus, endpoint, serverCode, kind, message, maintenanceMessage, "", 0L);
        }

        public BackendException(
                int httpStatus,
                String endpoint,
                String serverCode,
                ErrorKind kind,
                String message,
                String maintenanceMessage,
                String rawErrorBody) {
            this(httpStatus, endpoint, serverCode, kind, message, maintenanceMessage, rawErrorBody, 0L);
        }

        public BackendException(
                int httpStatus,
                String endpoint,
                String serverCode,
                ErrorKind kind,
                String message,
                String maintenanceMessage,
                String rawErrorBody,
                long retryAfterMs) {
            super(message);
            this.httpStatus = httpStatus;
            this.endpoint = endpoint != null ? endpoint : "";
            this.serverCode = serverCode != null ? serverCode : "";
            this.kind = kind != null ? kind : ErrorKind.D1_OR_SERVER_ERROR;
            this.accountDisabled = this.kind == ErrorKind.ACCOUNT_DISABLED;
            this.unauthorized = this.kind == ErrorKind.UNAUTHORIZED;
            this.maintenanceMode = this.kind == ErrorKind.MAINTENANCE_MODE
                    || "MAINTENANCE_MODE".equalsIgnoreCase(this.serverCode)
                    || "MAINTENANCE_ACTIVE".equalsIgnoreCase(this.serverCode);
            this.maintenanceMessage = maintenanceMessage != null && !maintenanceMessage.isEmpty()
                    ? maintenanceMessage
                    : (message != null ? message : "");
            this.networkError = this.kind == ErrorKind.NETWORK_OFFLINE
                    || this.kind == ErrorKind.NETWORK_TIMEOUT
                    || this.kind == ErrorKind.TLS_ERROR;
            this.rawErrorBody = rawErrorBody != null ? rawErrorBody : "";
            this.retryAfterMs = Math.max(0L, retryAfterMs);
        }

        public boolean isRetryableSubmissionError() {
            if (httpStatus == 429 || kind == ErrorKind.RATE_LIMITED) {
                return true;
            }
            if (httpStatus == 401 || httpStatus == 403 || accountDisabled) {
                return false;
            }
            if (httpStatus >= 400 && httpStatus < 500) {
                return false;
            }
            return networkError
                    || kind == ErrorKind.D1_OR_SERVER_ERROR
                    || kind == ErrorKind.MAINTENANCE_MODE
                    || kind == ErrorKind.INVALID_RESPONSE
                    || httpStatus >= 500;
        }

        public String toSafeDiagnosticSummary() {
            StringBuilder sb = new StringBuilder();
            if (getMessage() != null && !getMessage().isEmpty()) {
                sb.append(getMessage());
            } else {
                sb.append("Cloud sync failed.");
            }
            sb.append(" [");
            if (httpStatus > 0) {
                sb.append("HTTP ").append(httpStatus);
            } else {
                sb.append(kind.name());
            }
            if (!endpoint.isEmpty()) {
                sb.append(" ").append(endpoint);
            }
            if (!serverCode.isEmpty()) {
                sb.append(" ").append(serverCode);
            }
            sb.append("]");
            return sb.toString();
        }
    }

    public static final class StudentSessionResponse {
        public final String token;
        public final String uid;
        public final String telegramUserId;
        public final String displayName;
        public final long expiresAt;
        public final long expiresInSeconds;

        public StudentSessionResponse(
                String token,
                String uid,
                String telegramUserId,
                String displayName,
                long expiresAt,
                long expiresInSeconds) {
            this.token = token != null ? token : "";
            this.uid = uid != null ? uid : "";
            this.telegramUserId = telegramUserId != null ? telegramUserId : "";
            this.displayName = displayName != null ? displayName : "Student";
            this.expiresAt = Math.max(0L, expiresAt);
            this.expiresInSeconds = Math.max(0L, expiresInSeconds);
        }
    }

    public static final class AuthMeResponse {
        public final String uid;
        public final String email;
        public final String displayName;
        public final boolean emailVerified;
        public final boolean isAdmin;
        public final boolean isOwner;

        public AuthMeResponse(String uid, String email, String displayName, boolean emailVerified, boolean isAdmin) {
            this(uid, email, displayName, emailVerified, isAdmin, false);
        }

        public AuthMeResponse(String uid, String email, String displayName, boolean emailVerified, boolean isAdmin, boolean isOwner) {
            this.uid = uid;
            this.email = email;
            this.displayName = displayName;
            this.emailVerified = emailVerified;
            this.isAdmin = isAdmin;
            this.isOwner = isOwner;
        }
    }

    public static final class SyncResponse {
        public final String eveId;
        public final String telegramUserId;
        public final String telegramUsername;
        public final String phone;
        public final String username;
        public final String displayName;
        public final String bio;

        public SyncResponse(String eveId) {
            this(eveId, "", "", "", "", "", "");
        }

        public SyncResponse(
                String eveId,
                String telegramUserId,
                String telegramUsername,
                String phone,
                String username,
                String displayName,
                String bio) {
            this.eveId = eveId != null ? eveId : "";
            this.telegramUserId = telegramUserId != null ? telegramUserId : "";
            this.telegramUsername = telegramUsername != null ? telegramUsername : "";
            this.phone = phone != null ? phone : "";
            this.username = username != null ? username : "";
            this.displayName = displayName != null ? displayName : "";
            this.bio = bio != null ? bio : "";
        }
    }

    public static final class ProfileResponse {
        public final String id;
        public final String eveId;
        public final String email;
        public final String displayName;
        public final String dob;
        public final String category;
        public final Boolean pwd;
        public final String username;
        public final String bio;
        public final String phone;
        public final String photoUrl;
        public final String appVersion;
        public final boolean isOnline;

        public ProfileResponse(
                String id,
                String eveId,
                String email,
                String displayName,
                String dob,
                String category,
                String username,
                String bio,
                boolean isOnline) {
            this(id, eveId, email, displayName, dob, category, null, username, bio, "", "", "", isOnline);
        }

        public ProfileResponse(
                String id,
                String eveId,
                String email,
                String displayName,
                String dob,
                String category,
                String username,
                String bio,
                String phone,
                boolean isOnline) {
            this(id, eveId, email, displayName, dob, category, null, username, bio, phone, "", "", isOnline);
        }

        public ProfileResponse(
                String id,
                String eveId,
                String email,
                String displayName,
                String dob,
                String category,
                Boolean pwd,
                String username,
                String bio,
                String phone,
                String photoUrl,
                String appVersion,
                boolean isOnline) {
            this.id = id;
            this.eveId = eveId;
            this.email = email;
            this.displayName = displayName;
            this.dob = dob;
            this.category = category;
            this.pwd = pwd;
            this.username = username;
            this.bio = bio;
            this.phone = phone != null ? phone : "";
            this.photoUrl = photoUrl != null ? photoUrl : "";
            this.appVersion = appVersion != null ? appVersion : "";
            this.isOnline = isOnline;
        }
    }

    private final String baseUrl;
    private final HttpTransport transport;

    public EveBackendClient() {
        this(DEFAULT_WORKER_BASE_URL, new UrlConnectionTransport());
    }

    public EveBackendClient(String baseUrl, HttpTransport transport) {
        String normalized = (baseUrl == null || baseUrl.trim().isEmpty()) ? DEFAULT_WORKER_BASE_URL : baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        this.baseUrl = normalized;
        this.transport = transport != null ? transport : new UrlConnectionTransport();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public StudentSessionResponse fetchTelegramStudentSession(
            String telegramInitData,
            String telegramUserId,
            String displayName,
            String username,
            String phone,
            String photoUrl,
            String category,
            Boolean pwd,
            String appVersion) throws BackendException {
        String cleanProof = telegramInitData != null ? telegramInitData.trim() : "";
        if (cleanProof.isEmpty()) {
            throw new BackendException(401, "/api/auth/telegram-student-session", "TELEGRAM_PROOF_REQUIRED",
                    ErrorKind.UNAUTHORIZED, "Verified Telegram proof is required to sign in.");
        }
        String cleanTgId = telegramUserId != null ? telegramUserId.trim() : "";
        if (!cleanTgId.isEmpty() && !cleanTgId.matches("^[1-9]\\d{0,15}$")) {
            throw new BackendException(400, "/api/auth/telegram-student-session", "INVALID_TELEGRAM_ID",
                    ErrorKind.CLIENT_BAD_REQUEST, "Invalid Telegram user ID.");
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("telegramInitData", cleanProof);
            if (!cleanTgId.isEmpty()) {
                payload.put("telegramUserId", cleanTgId);
            }
            if (displayName != null && !displayName.trim().isEmpty()) {
                String cleanName = displayName.trim();
                payload.put("displayName", cleanName.length() > 100 ? cleanName.substring(0, 100) : cleanName);
            }
            if (username != null && !username.trim().isEmpty()) {
                payload.put("username", username.trim().replaceFirst("^@+", ""));
            }
            if (phone != null && !phone.trim().isEmpty()) {
                payload.put("phone", phone.trim());
            }
            if (photoUrl != null && EveUserProfile.isSafePhotoUrl(photoUrl)) {
                payload.put("photoUrl", photoUrl.trim());
            }
            if (category != null && !category.trim().isEmpty()) {
                payload.put("category", EveUserProfile.normalizeCategory(category));
            }
            if (pwd != null) {
                payload.put("pwd", pwd.booleanValue());
            }
            if (appVersion != null && !appVersion.trim().isEmpty()) {
                payload.put("appVersion", appVersion.trim());
            }
        } catch (JSONException e) {
            throw new BackendException(400, "/api/auth/telegram-student-session", "JSON_BUILD_ERROR",
                    ErrorKind.CLIENT_BAD_REQUEST, "Could not prepare student session payload.");
        }
        JSONObject data = executeJsonRequest("POST", "/api/auth/telegram-student-session", null, payload.toString());
        String token = optCleanString(data, "token", "");
        String resolvedUid = optCleanString(data, "uid", "");
        String resolvedTgId = optCleanString(data, "telegramUserId", "");
        if (token.isEmpty() || resolvedUid.isEmpty() || resolvedTgId.isEmpty()) {
            throw new BackendException(502, "/api/auth/telegram-student-session", "EMPTY_STUDENT_TOKEN",
                    ErrorKind.INVALID_RESPONSE, "Server returned an incomplete student session response.");
        }
        if (!cleanTgId.isEmpty() && !cleanTgId.equals(resolvedTgId)) {
            throw new BackendException(403, "/api/auth/telegram-student-session", "IDENTITY_MISMATCH",
                    ErrorKind.UNAUTHORIZED, "Server returned a session for a different Telegram account.");
        }
        return new StudentSessionResponse(
                token,
                resolvedUid,
                resolvedTgId,
                optCleanString(data, "displayName", "Student"),
                data.optLong("expiresAt", 0L),
                data.optLong("expiresInSeconds", 0L)
        );
    }

    public AuthMeResponse fetchAuthMe(String firebaseIdToken) throws BackendException {
        requireToken(firebaseIdToken, "/api/auth/me");
        JSONObject data = executeJsonRequest("GET", "/api/auth/me", firebaseIdToken, null);
        return new AuthMeResponse(
                optCleanString(data, "uid", ""),
                optCleanString(data, "email", ""),
                optCleanString(data, "displayName", "Student"),
                data.optBoolean("emailVerified", false),
                data.optBoolean("isAdmin", false),
                data.optBoolean("isOwner", false)
        );
    }

    public SyncResponse syncUserProfile(String firebaseIdToken, String displayName) throws BackendException {
        return syncUserProfile(firebaseIdToken, displayName, null, null);
    }

    public SyncResponse syncUserProfile(
            String firebaseIdToken,
            String displayName,
            String telegramUserId,
            String telegramUsername) throws BackendException {
        return syncUserProfile(firebaseIdToken, displayName, telegramUserId, telegramUsername, null, null, null);
    }

    public SyncResponse syncUserProfile(
            String firebaseIdToken,
            String displayName,
            String telegramUserId,
            String telegramUsername,
            String phone,
            String username,
            String bio) throws BackendException {
        return syncUserProfile(firebaseIdToken, displayName, telegramUserId, telegramUsername,
                phone, username, bio, null, null, null, null);
    }

    public SyncResponse syncUserProfile(
            String firebaseIdToken,
            String displayName,
            String telegramUserId,
            String telegramUsername,
            String phone,
            String username,
            String bio,
            String photoUrl,
            String category,
            Boolean pwd,
            String appVersion) throws BackendException {
        requireToken(firebaseIdToken, "/api/users/sync");
        String safeName = (displayName != null && !displayName.trim().isEmpty()) ? displayName.trim() : "Student";
        if (safeName.length() > 100) {
            safeName = safeName.substring(0, 100);
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("displayName", safeName);
            if (telegramUserId != null && !telegramUserId.trim().isEmpty()) {
                payload.put("telegramUserId", telegramUserId.trim());
            }
            if (telegramUsername != null) {
                String cleanTg = telegramUsername.trim().replaceFirst("^@+", "");
                if (!cleanTg.isEmpty()) {
                    payload.put("telegramUsername", cleanTg);
                }
            }
            if (username != null) {
                payload.put("username", username.trim().replaceFirst("^@+", ""));
            }
            if (phone != null && !phone.trim().isEmpty()) {
                payload.put("phone", phone.trim());
            }
            if (bio != null) {
                payload.put("bio", bio.trim());
            }
            if (photoUrl != null && EveUserProfile.isSafePhotoUrl(photoUrl)) {
                payload.put("photoUrl", photoUrl.trim());
            }
            if (category != null && !category.trim().isEmpty()) {
                payload.put("category", EveUserProfile.normalizeCategory(category));
            }
            if (pwd != null) {
                payload.put("pwd", pwd.booleanValue());
            }
            if (appVersion != null && !appVersion.trim().isEmpty()) {
                payload.put("appVersion", appVersion.trim());
            }
        } catch (JSONException e) {
            throw new BackendException(0, "/api/users/sync", "SERIALIZE_ERROR", ErrorKind.CLIENT_BAD_REQUEST,
                    "Failed to serialize profile sync payload.");
        }
        JSONObject data = executeJsonRequest("POST", "/api/users/sync", firebaseIdToken, payload.toString());
        String eveId = optCleanString(data, "eveId", "");
        if (eveId.isEmpty()) {
            throw new BackendException(200, "/api/users/sync", "MISSING_EVE_ID", ErrorKind.INVALID_RESPONSE,
                    "EVE Cloud did not return a confirmed EVE ID.");
        }
        return new SyncResponse(
                eveId,
                optCleanString(data, "telegramUserId", ""),
                optCleanString(data, "telegramUsername", ""),
                optCleanString(data, "phone", ""),
                optCleanString(data, "username", ""),
                optCleanString(data, "displayName", safeName),
                optCleanString(data, "bio", "")
        );
    }

    public ProfileResponse fetchUserProfile(String firebaseIdToken) throws BackendException {
        requireToken(firebaseIdToken, "/api/users/profile");
        JSONObject data = executeJsonRequest("GET", "/api/users/profile", firebaseIdToken, null);
        Boolean pwdVal = null;
        if (data.has("pwd") && !data.isNull("pwd")) {
            pwdVal = data.optBoolean("pwd", false);
        }
        return new ProfileResponse(
                optCleanString(data, "id", ""),
                optCleanString(data, "eveId", ""),
                optCleanString(data, "email", ""),
                optCleanString(data, "displayName", "Student"),
                optCleanString(data, "dob", ""),
                EveUserProfile.normalizeCategory(optCleanString(data, "category", "Not set")),
                pwdVal,
                optCleanString(data, "username", ""),
                optCleanString(data, "bio", ""),
                optCleanString(data, "phone", ""),
                optCleanString(data, "photoUrl", ""),
                optCleanString(data, "appVersion", ""),
                data.optBoolean("isOnline", false)
        );
    }

    public void updateUserProfile(String firebaseIdToken, JSONObject updates) throws BackendException {
        requireToken(firebaseIdToken, "/api/users/profile");
        executeRootJsonRequest("PUT", "/api/users/profile", firebaseIdToken, updates != null ? updates.toString() : "{}");
    }

    public void sendUserPresence(String bearerToken, String sessionId) throws BackendException {
        requireToken(bearerToken, "/api/users/presence");
        JSONObject payload = new JSONObject();
        try {
            payload.put("sessionId", sessionId != null ? sessionId : "");
        } catch (JSONException ignored) {
        }
        executeRootJsonRequest("POST", "/api/users/presence", bearerToken, payload.toString());
    }

    public void deleteUserPresence(String bearerToken, String sessionId) throws BackendException {
        requireToken(bearerToken, "/api/users/presence");
        JSONObject payload = new JSONObject();
        try {
            payload.put("sessionId", sessionId != null ? sessionId : "");
        } catch (JSONException ignored) {
        }
        executeRootJsonRequest("DELETE", "/api/users/presence", bearerToken, payload.toString());
    }

    public String uploadStudentAvatar(String bearerToken, byte[] imageBytes, String mimeType) throws BackendException {
        requireToken(bearerToken, "/api/users/avatar");
        if (imageBytes == null || imageBytes.length == 0) {
            throw new BackendException(400, "/api/users/avatar", "EMPTY_AVATAR",
                    ErrorKind.CLIENT_BAD_REQUEST, "Profile photo is empty.");
        }
        if (imageBytes.length > 1024 * 1024) {
            throw new BackendException(400, "/api/users/avatar", "AVATAR_TOO_LARGE",
                    ErrorKind.CLIENT_BAD_REQUEST, "Profile photo exceeds 1 MB.");
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("base64", android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP));
            if (mimeType != null && !mimeType.trim().isEmpty()) {
                payload.put("mimeType", mimeType.trim());
            }
        } catch (JSONException e) {
            throw new BackendException(400, "/api/users/avatar", "SERIALIZE_ERROR",
                    ErrorKind.CLIENT_BAD_REQUEST, "Unable to serialize avatar.");
        }
        JSONObject data = executeJsonRequest("POST", "/api/users/avatar", bearerToken, payload.toString());
        return optCleanString(data, "photoUrl", "");
    }

    public JSONArray fetchStudentNotifications(String bearerToken) throws BackendException {
        requireToken(bearerToken, "/api/users/notifications");
        JSONObject root = executeRootJsonRequest("GET", "/api/users/notifications", bearerToken, null);
        JSONArray arr = root.optJSONArray("data");
        return arr != null ? arr : new JSONArray();
    }

    public void deleteAccount(String firebaseIdToken) throws BackendException {
        requireToken(firebaseIdToken, "/api/users/account");
        executeRootJsonRequest("DELETE", "/api/users/account", firebaseIdToken, null);
    }

    public JSONArray fetchExamsJson(String firebaseIdToken) throws BackendException {
        requireToken(firebaseIdToken, "/api/exams");
        JSONObject root = executeRootJsonRequest("GET", "/api/exams", firebaseIdToken, null);
        JSONArray arr = root.optJSONArray("data");
        return arr != null ? arr : new JSONArray();
    }

    public JSONArray fetchGeneratedTestsJson(String firebaseIdToken, String examId) throws BackendException {
        String path = "/api/generated-tests";
        if (examId != null && !examId.trim().isEmpty()) {
            try {
                path = "/api/generated-tests?examId=" + URLEncoder.encode(examId.trim(), "UTF-8");
            } catch (UnsupportedEncodingException ignored) {
                path = "/api/generated-tests?examId=" + examId.trim();
            }
        }
        requireToken(firebaseIdToken, path);
        JSONObject root = executeRootJsonRequest("GET", path, firebaseIdToken, null);
        JSONArray arr = root.optJSONArray("data");
        return arr != null ? arr : new JSONArray();
    }

    public JSONArray fetchPinnedExamIdsJson(String firebaseIdToken) throws BackendException {
        String path = "/api/pins";
        requireToken(firebaseIdToken, path);
        JSONObject root = executeRootJsonRequest("GET", path, firebaseIdToken, null);
        JSONArray arr = root.optJSONArray("data");
        return arr != null ? arr : new JSONArray();
    }

    public boolean toggleExamPin(String firebaseIdToken, String examId) throws BackendException {
        String encoded;
        try {
            encoded = URLEncoder.encode(examId != null ? examId.trim() : "", "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException ignored) {
            encoded = examId != null ? examId.trim() : "";
        }
        String path = "/api/pins/" + encoded + "/toggle";
        requireToken(firebaseIdToken, path);
        JSONObject data = executeJsonRequest("POST", path, firebaseIdToken, "{}");
        return data.optBoolean("isPinned", false);
    }

    public JSONObject getJsonRoot(String path, String firebaseIdToken) throws BackendException {
        requireToken(firebaseIdToken, path);
        return executeRootJsonRequest("GET", path, firebaseIdToken, null);
    }

    public JSONObject getOptionalJsonRoot(String path, String firebaseIdToken) throws BackendException {
        return executeRootJsonRequest("GET", path, firebaseIdToken, null);
    }

    public JSONObject postJsonRoot(String path, String firebaseIdToken, JSONObject body) throws BackendException {
        requireToken(firebaseIdToken, path);
        return executeRootJsonRequest("POST", path, firebaseIdToken, body != null ? body.toString() : "{}", null);
    }

    public JSONObject postJsonRootWithSessionInstance(
            String path,
            String token,
            String sessionInstanceId,
            JSONObject body) throws BackendException {
        requireToken(token, path);
        String cleanInst = sessionInstanceId != null ? sessionInstanceId.trim() : "";
        return executeRootJsonRequest(
                "POST",
                path,
                token,
                body != null ? body.toString() : "{}",
                cleanInst.isEmpty() ? null : cleanInst
        );
    }

    /**
     * Executes a POST JSON request with an explicit read timeout (e.g. for server-side AI Copilot lookups
     * that perform search grounding or inline PDF extraction beyond the default 15s read timeout).
     */
    public JSONObject postJsonRootWithTimeout(
            String path,
            String firebaseIdToken,
            JSONObject body,
            int readTimeoutMs) throws BackendException {
        requireToken(firebaseIdToken, path);
        int safeReadTimeout = Math.max(READ_TIMEOUT_MS, readTimeoutMs);
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(safeReadTimeout);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty(HEADER_EVE_CLIENT, EVE_CLIENT_VERSION);
            conn.setRequestProperty("Authorization", "Bearer " + firebaseIdToken);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            byte[] bytes = (body != null ? body.toString() : "{}").getBytes(StandardCharsets.UTF_8);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            long retryAfterMs = parseRetryAfterMs(conn.getHeaderField("Retry-After"));
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String bodyText = UrlConnectionTransport.readStream(conn, stream);
            if (code >= 200 && code < 300) {
                return new JSONObject(bodyText.isEmpty() ? "{}" : bodyText);
            }
            JSONObject parsedErr = null;
            try {
                if (!bodyText.isEmpty()) parsedErr = new JSONObject(bodyText);
            } catch (JSONException ignored) {
            }
            String serverCode = parsedErr != null ? optCleanString(parsedErr, "code", "") : "";
            String errMsg = parsedErr != null ? optCleanString(parsedErr, "error", "") : "";
            if (code == 401) {
                throw new BackendException(401, path, serverCode.isEmpty() ? "AUTH_REQUIRED" : serverCode,
                        ErrorKind.UNAUTHORIZED, errMsg.isEmpty() ? "Authentication expired." : errMsg,
                        "", bodyText, retryAfterMs);
            }
            if (code == 503 && isMaintenance503Code(serverCode)) {
                throw handleMaintenance503(path, serverCode, parsedErr);
            }
            if (errMsg.isEmpty()) {
                errMsg = "Request failed (" + code + ").";
            }
            ErrorKind kind = code == 429
                    ? ErrorKind.RATE_LIMITED
                    : (code >= 500 ? ErrorKind.D1_OR_SERVER_ERROR : ErrorKind.CLIENT_BAD_REQUEST);
            throw new BackendException(code, path, serverCode, kind, errMsg, "", bodyText, retryAfterMs);
        } catch (BackendException be) {
            throw be;
        } catch (java.net.SocketTimeoutException e) {
            throw new BackendException(0, path, "NETWORK_TIMEOUT", ErrorKind.NETWORK_TIMEOUT,
                    "AI lookup timed out. Please try again.");
        } catch (IOException e) {
            throw new BackendException(0, path, "NETWORK_IO_ERROR", ErrorKind.NETWORK_OFFLINE,
                    e.getMessage() != null ? e.getMessage() : "Network error. Please retry.");
        } catch (JSONException e) {
            throw new BackendException(502, path, "INVALID_JSON", ErrorKind.INVALID_RESPONSE, "Invalid response from EVE Cloud.");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public JSONObject getPublicJsonRoot(String path) throws BackendException {
        return executeRootJsonRequest("GET", path, null, null);
    }

    public AppConfigResult fetchPublicAppConfig() throws BackendException {
        JSONObject root = getPublicJsonRoot("/api/app-config");
        return AppConfigResult.fromJson(root.optJSONObject("data"));
    }

    public JSONObject postBinaryRoot(String path, String firebaseIdToken, String contentType, byte[] payloadBytes) throws BackendException {
        return postBinaryRoot(path, firebaseIdToken, contentType, payloadBytes, null);
    }

    public JSONObject postBinaryRoot(
            String path,
            String firebaseIdToken,
            String contentType,
            byte[] payloadBytes,
            java.util.Map<String, String> extraHeaders) throws BackendException {
        requireToken(firebaseIdToken, path);
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty(HEADER_EVE_CLIENT, EVE_CLIENT_VERSION);
            conn.setRequestProperty("Authorization", "Bearer " + firebaseIdToken);
            conn.setRequestProperty("Content-Type", contentType != null ? contentType : "application/octet-stream");
            if (extraHeaders != null && !extraHeaders.isEmpty()) {
                for (java.util.Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        conn.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
            conn.setDoOutput(true);
            byte[] bytes = payloadBytes != null ? payloadBytes : new byte[0];
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String bodyText = UrlConnectionTransport.readStream(conn, stream);
            if (code >= 200 && code < 300) {
                return new JSONObject(bodyText.isEmpty() ? "{}" : bodyText);
            }
            JSONObject parsedErr = null;
            try {
                if (!bodyText.isEmpty()) parsedErr = new JSONObject(bodyText);
            } catch (JSONException ignored) {}
            String serverCode = parsedErr != null ? optCleanString(parsedErr, "code", "") : "";
            String errMsg = parsedErr != null ? optCleanString(parsedErr, "error", "") : "";
            if (code == 401) {
                throw new BackendException(401, path, serverCode.isEmpty() ? "AUTH_REQUIRED" : serverCode,
                        ErrorKind.UNAUTHORIZED, errMsg.isEmpty() ? "Authentication expired." : errMsg);
            }
            if (code == 503 && isMaintenance503Code(serverCode)) {
                throw handleMaintenance503(path, serverCode, parsedErr);
            }
            if (errMsg.isEmpty()) errMsg = "Upload failed (" + code + ").";
            throw new BackendException(code, path, serverCode, ErrorKind.CLIENT_BAD_REQUEST, errMsg);
        } catch (BackendException be) {
            throw be;
        } catch (IOException e) {
            throw new BackendException(0, path, "UPLOAD_IO_ERROR", ErrorKind.NETWORK_OFFLINE,
                    e.getMessage() != null ? e.getMessage() : "Upload failed due to network error.");
        } catch (JSONException e) {
            throw new BackendException(502, path, "INVALID_JSON", ErrorKind.INVALID_RESPONSE, "Invalid response from EVE Cloud.");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public JSONObject postMultipartPdfRootWithTimeout(
            String path,
            String firebaseIdToken,
            byte[] pdfBytes,
            String fileName,
            java.util.Map<String, String> textFields,
            int connectTimeoutMs,
            int readTimeoutMs) throws BackendException {
        requireToken(firebaseIdToken, path);
        byte[] fileData = pdfBytes != null ? pdfBytes : new byte[0];
        if (fileData.length > 15 * 1024 * 1024) {
            throw new BackendException(413, path, "PAYLOAD_TOO_LARGE",
                    ErrorKind.CLIENT_BAD_REQUEST, "PDF exceeds 15 MB limit.");
        }
        String safeFileName = (fileName != null && !fileName.trim().isEmpty() ? fileName.trim() : "official-syllabus.pdf")
                .replace("\r", "")
                .replace("\n", "")
                .replace("\"", "_");
        if (!safeFileName.toLowerCase(java.util.Locale.US).endsWith(".pdf")) {
            safeFileName = safeFileName + ".pdf";
        }
        String boundary = "----EvePdfBoundary" + System.currentTimeMillis();
        java.nio.charset.Charset utf8 = java.nio.charset.StandardCharsets.UTF_8;
        java.util.List<byte[]> prefixParts = new java.util.ArrayList<>();
        if (textFields != null && !textFields.isEmpty()) {
            for (java.util.Map.Entry<String, String> entry : textFields.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null) {
                    continue;
                }
                String cleanKey = k.trim().replace("\r", "").replace("\n", "").replace("\"", "");
                String cleanVal = v.trim();
                if (cleanKey.isEmpty() || cleanVal.isEmpty()) {
                    continue;
                }
                String part = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"" + cleanKey + "\"\r\n"
                        + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                        + cleanVal + "\r\n";
                prefixParts.add(part.getBytes(utf8));
            }
        }
        byte[] fileHeader = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + safeFileName + "\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n").getBytes(utf8);
        byte[] footer = ("\r\n--" + boundary + "--\r\n").getBytes(utf8);
        long totalLength = fileHeader.length + (long) fileData.length + footer.length;
        for (byte[] p : prefixParts) {
            totalLength += p.length;
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(Math.max(3_000, connectTimeoutMs));
            conn.setReadTimeout(Math.max(5_000, readTimeoutMs));
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty(HEADER_EVE_CLIENT, EVE_CLIENT_VERSION);
            conn.setRequestProperty("Authorization", "Bearer " + firebaseIdToken);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setDoOutput(true);
            if (totalLength <= Integer.MAX_VALUE) {
                conn.setFixedLengthStreamingMode((int) totalLength);
            } else {
                conn.setChunkedStreamingMode(64 * 1024);
            }
            // Stream parts directly without allocating a base64 string or second 15 MB buffer.
            try (OutputStream os = conn.getOutputStream()) {
                for (byte[] p : prefixParts) {
                    os.write(p);
                }
                os.write(fileHeader);
                int offset = 0;
                int chunkSize = 64 * 1024;
                while (offset < fileData.length) {
                    int count = Math.min(chunkSize, fileData.length - offset);
                    os.write(fileData, offset, count);
                    offset += count;
                }
                os.write(footer);
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String bodyText = UrlConnectionTransport.readStream(conn, stream);
            if (code >= 200 && code < 300) {
                return new JSONObject(bodyText.isEmpty() ? "{}" : bodyText);
            }
            JSONObject parsedErr = null;
            try {
                if (!bodyText.isEmpty()) parsedErr = new JSONObject(bodyText);
            } catch (JSONException ignored) {}
            String serverCode = parsedErr != null ? optCleanString(parsedErr, "code", "") : "";
            String errMsg = parsedErr != null ? optCleanString(parsedErr, "error", "") : "";
            if (code == 401) {
                throw new BackendException(401, path, serverCode.isEmpty() ? "AUTH_REQUIRED" : serverCode,
                        ErrorKind.UNAUTHORIZED, errMsg.isEmpty() ? "Authentication expired." : errMsg);
            }
            if (code == 503 && isMaintenance503Code(serverCode)) {
                throw handleMaintenance503(path, serverCode, parsedErr);
            }
            if (errMsg.isEmpty()) errMsg = "Upload failed (" + code + ").";
            throw new BackendException(code, path, serverCode, ErrorKind.CLIENT_BAD_REQUEST, errMsg);
        } catch (BackendException be) {
            throw be;
        } catch (IOException e) {
            throw new BackendException(0, path, "UPLOAD_IO_ERROR", ErrorKind.NETWORK_OFFLINE,
                    e.getMessage() != null ? e.getMessage() : "Upload failed due to network error.");
        } catch (JSONException e) {
            throw new BackendException(502, path, "INVALID_JSON", ErrorKind.INVALID_RESPONSE, "Invalid response from EVE Cloud.");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public JSONObject putJsonRoot(String path, String firebaseIdToken, JSONObject body) throws BackendException {
        requireToken(firebaseIdToken, path);
        return executeRootJsonRequest("PUT", path, firebaseIdToken, body != null ? body.toString() : "{}");
    }

    public JSONObject executeMultipartRoot(
            String method,
            String path,
            String firebaseIdToken,
            JSONObject metadata,
            byte[] fileBytes,
            String fileName,
            String fileMime,
            byte[] posterBytes,
            String posterMime) throws BackendException {
        requireToken(firebaseIdToken, path);
        String boundary = "----EveBoundary" + System.currentTimeMillis() + Long.toHexString(Double.doubleToLongBits(Math.random()));
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method != null ? method : "POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(30_000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty(HEADER_EVE_CLIENT, EVE_CLIENT_VERSION);
            conn.setRequestProperty("Authorization", "Bearer " + firebaseIdToken);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setDoOutput(true);
            conn.setChunkedStreamingMode(16384);

            try (OutputStream os = conn.getOutputStream()) {
                if (metadata != null) {
                    writeMultipartTextField(os, boundary, "metadata", metadata.toString());
                }
                if (fileBytes != null && fileBytes.length > 0) {
                    String safeName = (fileName != null && !fileName.trim().isEmpty()) ? fileName.trim() : "banner.bin";
                    String safeMime = (fileMime != null && !fileMime.trim().isEmpty()) ? fileMime.trim() : "application/octet-stream";
                    writeMultipartFileField(os, boundary, "file", safeName, safeMime, fileBytes);
                }
                if (posterBytes != null && posterBytes.length > 0) {
                    String safePosterMime = (posterMime != null && !posterMime.trim().isEmpty()) ? posterMime.trim() : "image/jpeg";
                    String posterExt = safePosterMime.contains("png") ? "png" : (safePosterMime.contains("webp") ? "webp" : "jpg");
                    writeMultipartFileField(os, boundary, "poster", "poster." + posterExt, safePosterMime, posterBytes);
                }
                os.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String bodyText = UrlConnectionTransport.readStream(conn, stream);
            if (code >= 200 && code < 300) {
                return new JSONObject(bodyText.isEmpty() ? "{}" : bodyText);
            }
            JSONObject parsedErr = null;
            try {
                if (!bodyText.isEmpty()) parsedErr = new JSONObject(bodyText);
            } catch (JSONException ignored) {}
            String serverCode = parsedErr != null ? optCleanString(parsedErr, "code", "") : "";
            String errMsg = parsedErr != null ? optCleanString(parsedErr, "error", "") : "";
            if (code == 401) {
                throw new BackendException(401, path, serverCode.isEmpty() ? "AUTH_REQUIRED" : serverCode,
                        ErrorKind.UNAUTHORIZED, errMsg.isEmpty() ? "Authentication expired." : errMsg);
            }
            if (code == 503 && isMaintenance503Code(serverCode)) {
                throw handleMaintenance503(path, serverCode, parsedErr);
            }
            if (errMsg.isEmpty()) errMsg = "Request failed (" + code + ").";
            throw new BackendException(code, path, serverCode, ErrorKind.CLIENT_BAD_REQUEST, errMsg);
        } catch (BackendException be) {
            throw be;
        } catch (IOException e) {
            throw new BackendException(0, path, "UPLOAD_IO_ERROR", ErrorKind.NETWORK_OFFLINE,
                    e.getMessage() != null ? e.getMessage() : "Upload failed due to network error.");
        } catch (JSONException e) {
            throw new BackendException(502, path, "INVALID_JSON", ErrorKind.INVALID_RESPONSE, "Invalid response from EVE Cloud.");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void writeMultipartTextField(OutputStream os, String boundary, String name, String value) throws IOException {
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n"
                + "Content-Type: application/json; charset=UTF-8\r\n\r\n";
        os.write(header.getBytes(StandardCharsets.UTF_8));
        os.write(value.getBytes(StandardCharsets.UTF_8));
        os.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void writeMultipartFileField(OutputStream os, String boundary, String fieldName, String fileName, String mime, byte[] data) throws IOException {
        String cleanName = fileName.replace("\"", "_").replace("\r", "").replace("\n", "");
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"" + cleanName + "\"\r\n"
                + "Content-Type: " + mime + "\r\n\r\n";
        os.write(header.getBytes(StandardCharsets.UTF_8));
        os.write(data);
        os.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    public JSONObject deleteJsonRoot(String path, String firebaseIdToken) throws BackendException {
        requireToken(firebaseIdToken, path);
        return executeRootJsonRequest("DELETE", path, firebaseIdToken, null);
    }

    private static String optCleanString(JSONObject obj, String key, String fallback) {
        if (obj == null || obj.isNull(key)) {
            return fallback;
        }
        String value = obj.optString(key, fallback);
        return (value == null || "null".equalsIgnoreCase(value.trim())) ? fallback : value;
    }

    private void requireToken(String token, String endpoint) throws BackendException {
        if (token == null || token.trim().isEmpty()) {
            throw new BackendException(401, endpoint, "MISSING_TOKEN", ErrorKind.UNAUTHORIZED,
                    "Missing Firebase authentication token.");
        }
    }

    private JSONObject executeJsonRequest(String method, String path, String token, String jsonBody) throws BackendException {
        JSONObject parsed = executeRootJsonRequest(method, path, token, jsonBody);
        JSONObject data = parsed.optJSONObject("data");
        return data != null ? data : new JSONObject();
    }

    private JSONObject executeRootJsonRequest(String method, String path, String token, String jsonBody) throws BackendException {
        return executeRootJsonRequest(method, path, token, jsonBody, null);
    }

    private JSONObject executeRootJsonRequest(
            String method,
            String path,
            String token,
            String jsonBody,
            String sessionInstanceId) throws BackendException {
        HttpResponse response;
        try {
            response = (sessionInstanceId != null && !sessionInstanceId.isEmpty())
                    ? transport.execute(method, baseUrl + path, token, jsonBody, sessionInstanceId)
                    : transport.execute(method, baseUrl + path, token, jsonBody);
        } catch (SocketTimeoutException e) {
            throw new BackendException(0, path, "SOCKET_TIMEOUT", ErrorKind.NETWORK_TIMEOUT,
                    "Connection to EVE Cloud timed out. Will retry when network stabilizes.");
        } catch (UnknownHostException e) {
            throw new BackendException(0, path, "DNS_OFFLINE", ErrorKind.NETWORK_OFFLINE,
                    "No internet connection. Working with cached session until connectivity returns.");
        } catch (SSLException e) {
            throw new BackendException(0, path, "SSL_HANDSHAKE_ERROR", ErrorKind.TLS_ERROR,
                    "Secure HTTPS connection to EVE Cloud failed.");
        } catch (IOException e) {
            throw new BackendException(0, path, "IO_NETWORK_ERROR", ErrorKind.NETWORK_OFFLINE,
                    "Unable to reach EVE Cloud. Working offline with cached session.");
        }

        JSONObject parsed = null;
        if (response.body != null && !response.body.trim().isEmpty()) {
            try {
                parsed = new JSONObject(response.body);
            } catch (JSONException ignored) {
            }
        }

        String serverCode = parsed != null ? optCleanString(parsed, "code", "") : "";

        if (response.statusCode == 401) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "Authentication expired. Please sign in again.")
                    : "Authentication expired. Please sign in again.";
            throw new BackendException(401, path, serverCode.isEmpty() ? "AUTH_REQUIRED" : serverCode,
                    ErrorKind.UNAUTHORIZED, err);
        }
        if (response.statusCode == 403) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "This account is disabled.")
                    : "This account is disabled.";
            String suspensionReason = parsed != null ? optCleanString(parsed, "suspensionReason", "") : "";
            String lower = err.toLowerCase(java.util.Locale.US);
            boolean disabled = "ACCOUNT_DISABLED".equalsIgnoreCase(serverCode)
                    || lower.contains("disabled")
                    || lower.contains("suspended")
                    || !suspensionReason.isEmpty();
            if (!suspensionReason.isEmpty() && !err.contains(suspensionReason)) {
                err = "Account suspended: " + suspensionReason;
            }
            throw new BackendException(403, path, serverCode.isEmpty() ? "FORBIDDEN" : serverCode,
                    disabled ? ErrorKind.ACCOUNT_DISABLED : ErrorKind.UNAUTHORIZED, err, null, response.body);
        }
        if (response.statusCode == 426 || "UPGRADE_REQUIRED".equalsIgnoreCase(serverCode)) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "Please update EVE to continue.")
                    : "Please update EVE to continue.";
            throw new BackendException(response.statusCode, path, serverCode.isEmpty() ? "UPGRADE_REQUIRED" : serverCode,
                    ErrorKind.UPGRADE_REQUIRED, err, null, response.body, response.retryAfterMs);
        }
        if (response.statusCode == 409 && isSessionConflictCode(serverCode)) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "This test session changed or expired. Your saved answers were preserved.")
                    : "This test session changed or expired. Your saved answers were preserved.";
            throw new BackendException(409, path, serverCode, ErrorKind.SESSION_CONFLICT, err, null, response.body, response.retryAfterMs);
        }
        if (response.statusCode == 429) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "Too many requests. Please wait before retrying.")
                    : "Too many requests. Please wait before retrying.";
            throw new BackendException(429, path, serverCode.isEmpty() ? "RATE_LIMITED" : serverCode,
                    ErrorKind.RATE_LIMITED, err, null, response.body, response.retryAfterMs);
        }
        if (response.statusCode >= 400 && response.statusCode < 500) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "Request rejected (" + response.statusCode + ").")
                    : "Request rejected (" + response.statusCode + ").";
            throw new BackendException(response.statusCode, path, serverCode, ErrorKind.CLIENT_BAD_REQUEST, err, null, response.body, response.retryAfterMs);
        }
        if (response.statusCode == 503 && isMaintenance503Code(serverCode)) {
            BackendException mx = handleMaintenance503(path, serverCode, parsed);
            throw new BackendException(mx.httpStatus, mx.endpoint, mx.serverCode, mx.kind,
                    mx.getMessage(), mx.maintenanceMessage, mx.rawErrorBody, response.retryAfterMs);
        }
        if (response.statusCode < 200 || response.statusCode >= 300) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "EVE Cloud server error (" + response.statusCode + ").")
                    : "EVE Cloud server error (" + response.statusCode + ").";
            throw new BackendException(response.statusCode, path, serverCode.isEmpty() ? "SERVER_ERROR" : serverCode,
                    ErrorKind.D1_OR_SERVER_ERROR, err, null, response.body, response.retryAfterMs);
        }
        if (parsed == null || !parsed.optBoolean("success", false)) {
            String err = parsed != null
                    ? optCleanString(parsed, "error", "Unexpected response from EVE Cloud.")
                    : "Unexpected response from EVE Cloud.";
            throw new BackendException(response.statusCode, path, serverCode.isEmpty() ? "INVALID_PAYLOAD" : serverCode,
                    ErrorKind.INVALID_RESPONSE, err);
        }
        return parsed;
    }

    public static boolean isSessionConflictCode(String serverCode) {
        return "SESSION_INSTANCE_MISMATCH".equalsIgnoreCase(serverCode)
                || "SESSION_INSTANCE_REQUIRED".equalsIgnoreCase(serverCode)
                || "SESSION_INVALID".equalsIgnoreCase(serverCode);
    }

    public static boolean isMaintenance503Code(String serverCode) {
        return "MAINTENANCE_MODE".equalsIgnoreCase(serverCode) || "MAINTENANCE_ACTIVE".equalsIgnoreCase(serverCode);
    }

    static BackendException handleMaintenance503(String path, String serverCode, JSONObject parsed) {
        String fallbackMsg = "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
        String msg = parsed != null
                ? optCleanString(parsed, "maintenanceMessage", optCleanString(parsed, "error", fallbackMsg))
                : fallbackMsg;
        String eta = parsed != null ? optCleanString(parsed, "eta", optCleanString(parsed, "maintenanceEta", "")) : "";
        long endAt = parsed != null ? (parsed.has("endAt") ? parsed.optLong("endAt", 0L) : parsed.optLong("maintenanceEndAt", 0L)) : 0L;
        long serverNow = parsed != null ? (parsed.has("serverNow") ? parsed.optLong("serverNow", 0L) : parsed.optLong("serverTime", 0L)) : 0L;
        String bannerType = parsed != null ? optCleanString(parsed, "bannerType", optCleanString(parsed, "maintenanceBannerType", "info")) : "info";
        String timerStyle = parsed != null ? optCleanString(parsed, "maintenanceTimerStyle", "minimal_bold") : "minimal_bold";
        MaintenanceSignal signal = new MaintenanceSignal(msg, eta, endAt, serverNow, bannerType, timerStyle, android.os.SystemClock.elapsedRealtime());
        notifyMaintenanceDetected(signal);
        String resolvedCode = (serverCode == null || serverCode.trim().isEmpty()) ? "MAINTENANCE_ACTIVE" : serverCode;
        return new BackendException(503, path, resolvedCode, ErrorKind.MAINTENANCE_MODE, msg, msg);
    }

    private static void notifyMaintenanceDetected(MaintenanceSignal signal) {
        if (signal == null) {
            return;
        }
        lastMaintenanceSignal = signal;
        MaintenanceSignalObserver observer = maintenanceSignalObserver;
        if (observer != null) {
            try {
                observer.onMaintenanceSignal(signal);
            } catch (Throwable ignored) {
            }
        }
        MaintenanceSignalListener listener = maintenanceSignalListener;
        if (listener != null) {
            try {
                listener.onMaintenanceDetected(signal.message);
            } catch (Throwable ignored) {
            }
        }
    }

    public static final class UrlConnectionTransport implements HttpTransport {
        @Override
        public HttpResponse execute(String method, String urlString, String bearerToken, String jsonBody) throws IOException {
            return execute(method, urlString, bearerToken, jsonBody, null);
        }

        @Override
        public HttpResponse execute(
                String method,
                String urlString,
                String bearerToken,
                String jsonBody,
                String sessionInstanceId) throws IOException {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlString);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod(method);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty(HEADER_EVE_CLIENT, EVE_CLIENT_VERSION);
                if (sessionInstanceId != null && !sessionInstanceId.trim().isEmpty()) {
                    conn.setRequestProperty(HEADER_EVE_SESSION_INSTANCE, sessionInstanceId.trim());
                }
                if (bearerToken != null && !bearerToken.trim().isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
                }
                if (jsonBody != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bytes);
                    }
                }
                int code = conn.getResponseCode();
                long retryAfterMs = parseRetryAfterMs(conn.getHeaderField("Retry-After"));
                InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = readStream(conn, stream);
                return new HttpResponse(code, body, retryAfterMs);
            } catch (IOException e) {
                if (conn != null) {
                    conn.disconnect();
                }
                throw e;
            }
        }

        private static String readStream(HttpURLConnection conn, InputStream stream) throws IOException {
            if (stream == null) {
                return "";
            }
            InputStream effectiveStream = stream;
            String encoding = conn != null ? conn.getContentEncoding() : null;
            if (encoding != null && encoding.toLowerCase(java.util.Locale.US).contains("gzip")) {
                effectiveStream = new GZIPInputStream(stream);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(effectiveStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            return sb.toString();
        }
    }
}
