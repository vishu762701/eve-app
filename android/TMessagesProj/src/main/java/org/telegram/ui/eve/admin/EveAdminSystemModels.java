package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Domain JSON parsers and serializers for Dashboard, Audit Log, Analytics, Crashes, Security, and System Config.
 */
public final class EveAdminSystemModels {

    private EveAdminSystemModels() {
    }

    static String clean(JSONObject o, String key, String fallback) {
        if (o == null || o.isNull(key)) {
            return fallback;
        }
        String value = o.optString(key, fallback);
        return (value == null || "null".equalsIgnoreCase(value.trim())) ? fallback : value;
    }

    public static List<EveAdminModels.AuditLogEntry> parseAuditLogList(JSONArray arr) {
        List<EveAdminModels.AuditLogEntry> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.AuditLogEntry(
                    clean(o, "id", ""),
                    clean(o, "actionType", "ACTION"),
                    clean(o, "description", ""),
                    clean(o, "adminEmail", ""),
                    o.optLong("timestamp", 0L)
            ));
        }
        return out;
    }

    public static EveAdminModels.DashboardSnapshot parseDashboardSnapshot(JSONObject data, long fallbackDurationMs) {
        if (data == null) {
            return null;
        }
        JSONObject profileJson = data.optJSONObject("adminProfile");
        if (profileJson == null) {
            return null;
        }
        EveAdminModels.AdminProfile profile = EveAdminModels.AdminProfile.fromJson(profileJson);
        JSONObject metrics = data.optJSONObject("metrics");
        if (metrics == null) {
            metrics = new JSONObject();
        }
        List<EveAdminModels.AdminExamItem> exams = EveAdminModels.AdminExamItem.parseList(data.optJSONArray("exams"));
        List<EveAdminModels.AdminGeneratedTestItem> tests = EveAdminModels.AdminGeneratedTestItem.parseList(data.optJSONArray("generatedTests"));
        List<EveAdminModels.AuditLogEntry> recent = EveAdminModels.AuditLogEntry.parseList(data.optJSONArray("recentActions"));
        List<String> warnings = new ArrayList<>();
        JSONArray warnArr = data.optJSONArray("partialErrors");
        if (warnArr != null) {
            for (int i = 0; i < warnArr.length(); i++) {
                String w = warnArr.optString(i, "").trim();
                if (!w.isEmpty()) {
                    warnings.add(w);
                }
            }
        }
        int totalExams = metrics.has("totalExams") ? metrics.optInt("totalExams", exams.size()) : exams.size();
        int publishedExams = metrics.optInt("publishedExams", 0);
        int pausedExams = metrics.optInt("pausedExams", 0);
        int archivedExams = metrics.optInt("archivedExams", 0);
        int draftExams = metrics.optInt("draftExams", Math.max(0, totalExams - publishedExams - pausedExams - archivedExams));
        int totalTests = metrics.optInt("totalTests", tests.size());
        int liveTests = metrics.optInt("liveTests", 0);
        int draftTests = metrics.optInt("draftTests", Math.max(0, totalTests - liveTests));
        int pendingReviewTests = metrics.has("pendingReviewTests")
                ? Math.max(0, metrics.optInt("pendingReviewTests", 0))
                : draftTests;
        int totalAttempts = metrics.optInt("totalAttempts", 0);
        int completedAttempts = metrics.optInt("completedAttempts", totalAttempts);
        JSONObject appStatus = data.optJSONObject("appStatus");
        boolean hasAppStatus = appStatus != null;
        boolean appMaintenanceMode = appStatus != null && appStatus.optBoolean("maintenanceMode", false);
        long appMaintenanceStartedAt = appStatus != null ? Math.max(0L, appStatus.optLong("maintenanceStartedAt", 0L)) : 0L;
        long appMaintenanceEndAt = appStatus != null ? Math.max(0L, appStatus.optLong("maintenanceEndAt", 0L)) : 0L;
        int appMinSupportedVersionCode = appStatus != null
                ? Math.max(1, appStatus.optInt("minSupportedVersionCode", 1))
                : 1;
        int openReportsCount = metrics.has("openReportsCount")
                ? Math.max(0, metrics.optInt("openReportsCount", 0))
                : Math.max(0, metrics.optInt("pendingReports", 0));
        long loadedAt = data.optLong("loadedAt", System.currentTimeMillis());
        long durationMs = fallbackDurationMs > 0 ? fallbackDurationMs : data.optLong("durationMs", 0L);

        return new EveAdminModels.DashboardSnapshot(
                profile,
                metrics.optInt("totalStudents", 0),
                metrics.optInt("activeStudents", 0),
                totalExams,
                publishedExams,
                draftExams,
                pausedExams,
                archivedExams,
                totalTests,
                liveTests,
                pendingReviewTests,
                draftTests,
                totalAttempts,
                completedAttempts,
                metrics.optInt("totalTransactions", 0),
                metrics.optInt("paidTransactions", 0),
                metrics.optLong("totalRevenueInr", 0L),
                metrics.optInt("pendingTransactions", 0),
                metrics.optInt("activePremiumUsers", 0),
                openReportsCount,
                metrics.optDouble("averageScorePct", 0.0),
                hasAppStatus,
                appMaintenanceMode,
                appMaintenanceStartedAt,
                appMaintenanceEndAt,
                appMinSupportedVersionCode,
                exams,
                tests,
                recent,
                false,
                false,
                warnings,
                loadedAt,
                durationMs
        );
    }

    public static JSONObject dashboardSnapshotToCacheJson(EveAdminModels.DashboardSnapshot s) {
        JSONObject root = new JSONObject();
        try {
            if (s.adminProfile != null) {
                JSONObject p = new JSONObject();
                p.put("email", s.adminProfile.email);
                p.put("isOwner", s.adminProfile.isOwner);
                p.put("customTitle", s.adminProfile.customTitle);
                JSONArray rArr = new JSONArray();
                for (String r : s.adminProfile.rights) {
                    rArr.put(r);
                }
                p.put("rights", rArr);
                root.put("adminProfile", p);
            }
            JSONObject m = new JSONObject();
            m.put("totalStudents", s.totalStudents);
            m.put("activeStudents", s.activeStudents);
            m.put("totalExams", s.totalExams);
            m.put("publishedExams", s.publishedExams);
            m.put("draftExams", s.draftExams);
            m.put("pausedExams", s.pausedExams);
            m.put("archivedExams", s.archivedExams);
            m.put("totalTests", s.totalTests);
            m.put("liveTests", s.liveTests);
            m.put("pendingReviewTests", s.pendingReviewTests);
            m.put("draftTests", s.draftTests);
            m.put("totalAttempts", s.totalAttempts);
            m.put("completedAttempts", s.completedAttempts);
            m.put("totalTransactions", s.totalTransactions);
            m.put("paidTransactions", s.paidTransactions);
            m.put("totalRevenueInr", s.totalRevenueInr);
            m.put("pendingTransactions", s.pendingTransactions);
            m.put("activePremiumUsers", s.activePremiumUsers);
            m.put("pendingReports", s.pendingReports);
            m.put("openReportsCount", s.openReportsCount);
            m.put("averageScorePct", s.averageScorePct);
            root.put("metrics", m);
            if (s.hasAppStatus) {
                JSONObject st = new JSONObject();
                st.put("maintenanceMode", s.appMaintenanceMode);
                st.put("maintenanceStartedAt", s.appMaintenanceStartedAt);
                st.put("maintenanceEndAt", s.appMaintenanceEndAt);
                st.put("minSupportedVersionCode", s.appMinSupportedVersionCode);
                root.put("appStatus", st);
            }

            JSONArray exArr = new JSONArray();
            for (EveAdminModels.AdminExamItem ex : s.exams) {
                JSONObject o = new JSONObject();
                o.put("id", ex.id);
                o.put("examName", ex.examName);
                o.put("category", ex.category);
                o.put("timeLimitMinutes", ex.timeLimitMinutes);
                o.put("questionCount", ex.questionCount);
                if (ex.bankQuestionCount >= 0) o.put("bankQuestionCount", ex.bankQuestionCount);
                if (ex.topicCount >= 0) o.put("topicCount", ex.topicCount);
                o.put("testNumber", ex.testNumber);
                o.put("negativeMarkingText", ex.negativeMarkingText);
                o.put("publishMode", ex.publishMode);
                o.put("parentExamId", ex.parentExamId);
                o.put("syllabusFileName", ex.syllabusFileName);
                o.put("syllabusUrl", ex.syllabusUrl);
                o.put("syllabusOutline", ex.syllabusOutline);
                o.put("officialSyllabusUrl", ex.officialSyllabusUrl);
                o.put("syllabusHash", ex.syllabusHash);
                o.put("syllabusCheckedAt", ex.syllabusCheckedAtMs);
                o.put("imageUrl", ex.imageUrl);
                o.put("avatarUrl", ex.avatarUrl);
                o.put("avatarEmoji", ex.avatarEmoji);
                if (ex.avatarColor >= 0) o.put("avatarColor", ex.avatarColor);
                exArr.put(o);
            }
            root.put("exams", exArr);

            JSONArray gtArr = new JSONArray();
            for (EveAdminModels.AdminGeneratedTestItem gt : s.generatedTests) {
                JSONObject o = new JSONObject();
                o.put("id", gt.id);
                o.put("examId", gt.examId);
                o.put("examName", gt.examName);
                o.put("title", gt.title);
                o.put("testNumber", gt.testNumber);
                o.put("status", gt.status);
                o.put("questionCount", gt.questionCount);
                o.put("generatedAt", gt.generatedAtMs);
                gtArr.put(o);
            }
            root.put("generatedTests", gtArr);

            JSONArray actArr = new JSONArray();
            for (EveAdminModels.AuditLogEntry entry : s.recentActions) {
                JSONObject o = new JSONObject();
                o.put("id", entry.id);
                o.put("actionType", entry.actionType);
                o.put("description", entry.description);
                o.put("adminEmail", entry.adminEmail);
                o.put("timestamp", entry.timestamp);
                actArr.put(o);
            }
            root.put("recentActions", actArr);
            JSONArray warnArr = new JSONArray();
            for (String w : s.partialWarnings) {
                warnArr.put(w);
            }
            root.put("partialErrors", warnArr);
            root.put("loadedAt", s.loadedAtMs);
            root.put("durationMs", s.loadDurationMs);
        } catch (Exception ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        return root;
    }

    public static List<EveAdminModels.ExamAnalyticsItem> parseExamAnalyticsList(JSONArray arr) {
        List<EveAdminModels.ExamAnalyticsItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.ExamAnalyticsItem(
                    clean(o, "examId", ""),
                    clean(o, "examName", ""),
                    clean(o, "category", "General"),
                    clean(o, "parentExamId", ""),
                    clean(o, "parentExamName", ""),
                    o.optInt("attemptCount", 0),
                    o.optInt("uniqueUsers", 0),
                    o.optDouble("averageScore", 0.0),
                    o.optDouble("highestScore", 0.0),
                    o.optDouble("avgNormalizedPct", 0.0),
                    clean(o, "declaredDifficulty", "")
            ));
        }
        return out;
    }

    public static EveAdminModels.ScopedExamAnalyticsBundle parseScopedExamAnalyticsBundle(JSONObject root) {
        if (root == null) {
            return new EveAdminModels.ScopedExamAnalyticsBundle(
                    Collections.emptyList(), "", 0, 0, 0, 0, 0.0, "", "", "");
        }
        List<EveAdminModels.ExamAnalyticsItem> items = parseExamAnalyticsList(root.optJSONArray("data"));
        JSONObject summary = root.optJSONObject("scopeSummary");
        String parentName = clean(root, "parentExamName", summary != null ? clean(summary, "parentExamName", "") : "");
        int windowDays = root.optInt("windowDays", summary != null ? summary.optInt("windowDays", 0) : 0);
        int sampleCount = root.optInt("sampleCount", summary != null ? summary.optInt("sampleCount", 0) : 0);
        int attemptCount = summary != null ? summary.optInt("attemptCount", sampleCount) : sampleCount;
        int uniqueUsers = summary != null ? summary.optInt("uniqueUsers", 0) : 0;
        double avgNorm = summary != null ? summary.optDouble("avgNormalizedPct", 0.0) : 0.0;
        String decDiff = summary != null ? clean(summary, "declaredDifficulty", "") : "";
        String decDiffLabel = summary != null ? clean(summary, "declaredDifficultyLabel", "") : "";
        StringBuilder breakdownSb = new StringBuilder();
        JSONArray bdArr = summary != null ? summary.optJSONArray("difficultyBreakdown") : null;
        if (bdArr != null) {
            for (int i = 0; i < bdArr.length(); i++) {
                JSONObject b = bdArr.optJSONObject(i);
                if (b == null) continue;
                String lbl = clean(b, "label", clean(b, "difficulty", ""));
                int cnt = b.optInt("attemptCount", 0);
                double pct = b.optDouble("avgNormalizedPct", 0.0);
                if (lbl.isEmpty() || cnt <= 0) continue;
                if (breakdownSb.length() > 0) breakdownSb.append(" \u2022 ");
                breakdownSb.append(lbl).append(": ").append(Math.round(pct)).append("% (").append(cnt).append(")");
            }
        }
        return new EveAdminModels.ScopedExamAnalyticsBundle(
                items, parentName, windowDays, sampleCount, attemptCount, uniqueUsers,
                avgNorm, decDiff, decDiffLabel, breakdownSb.toString());
    }

    public static List<EveAdminModels.QuestionAnalyticsItem> parseQuestionAnalyticsList(JSONArray arr) {
        List<EveAdminModels.QuestionAnalyticsItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.QuestionAnalyticsItem(
                    clean(o, "id", ""),
                    clean(o, "examId", ""),
                    clean(o, "examName", ""),
                    clean(o, "questionId", ""),
                    o.optInt("questionNumber", i + 1),
                    clean(o, "questionText", ""),
                    clean(o, "topic", ""),
                    o.optInt("attempts", 0),
                    o.optInt("correct", 0),
                    o.optInt("wrong", 0),
                    o.optInt("unattempted", 0),
                    o.optDouble("wrongRate", 0.0),
                    o.optDouble("accuracy", 0.0)
            ));
        }
        return out;
    }

    public static EveAdminModels.CrashSignatureItem parseCrashSignature(JSONObject o) {
        if (o == null) return null;
        return new EveAdminModels.CrashSignatureItem(
                clean(o, "signature", ""),
                clean(o, "exception_class", clean(o, "exceptionClass", "")),
                clean(o, "top_frame", clean(o, "topFrame", "")),
                clean(o, "sanitized_message", clean(o, "sanitizedMessage", "")),
                o.optInt("occurrence_count", o.optInt("occurrenceCount", 1)),
                clean(o, "status", "open"),
                clean(o, "suggested_cause", clean(o, "suggestedCause", "")),
                o.optLong("first_seen", o.optLong("firstSeen", 0L)),
                o.optLong("last_seen", o.optLong("lastSeen", 0L)),
                clean(o, "plainEnglishSummary", clean(o, "plain_english_summary", "")),
                clean(o, "whereItHappened", clean(o, "where_it_happened", ""))
        );
    }

    public static List<EveAdminModels.CrashSignatureItem> parseCrashSignatureList(JSONArray arr) {
        List<EveAdminModels.CrashSignatureItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            EveAdminModels.CrashSignatureItem parsed = parseCrashSignature(arr.optJSONObject(i));
            if (parsed != null) {
                out.add(parsed);
            }
        }
        return out;
    }

    public static List<EveAdminModels.CrashIncidentItem> parseCrashIncidentList(JSONArray arr) {
        List<EveAdminModels.CrashIncidentItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.CrashIncidentItem(
                    clean(o, "id", ""),
                    clean(o, "app_version_name", clean(o, "appVersionName", "")),
                    o.optInt("app_version_code", o.optInt("appVersionCode", 0)),
                    o.optInt("android_sdk", o.optInt("androidSdk", 0)),
                    clean(o, "device_model", clean(o, "deviceModel", "")),
                    clean(o, "anr_or_exit_reason", clean(o, "anrOrExitReason", "")),
                    clean(o, "sanitized_frames_json", clean(o, "sanitizedFramesJson", "")),
                    o.optLong("timestamp", 0L),
                    o.optInt("is_synthetic", 0) == 1 || o.optBoolean("isSynthetic", false)
            ));
        }
        return out;
    }

    public static List<EveAdminModels.SecurityEventItem> parseSecurityEventList(JSONArray arr) {
        List<EveAdminModels.SecurityEventItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.SecurityEventItem(
                    clean(o, "id", ""),
                    clean(o, "kind", "app_error"),
                    clean(o, "severity", "low"),
                    clean(o, "operation", ""),
                    clean(o, "category", ""),
                    o.optInt("status", 500),
                    o.optBoolean("retryable", false),
                    clean(o, "correlationId", ""),
                    clean(o, "plainEnglishTitle", ""),
                    clean(o, "plainEnglishDetail", ""),
                    o.optLong("timestamp", 0L)
            ));
        }
        return out;
    }

    public static EveAdminModels.AppConfigModel parseAppConfig(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.AppConfigModel(1, false, "", "draft", "Announcements", "", "", "", "gemini", "", "");
        }
        int minVer = data.has("minSupportedVersionCode")
                ? data.optInt("minSupportedVersionCode", 1)
                : data.optInt("minimum_supported_version_code", 1);
        int latestVer = data.has("latestVersionCode")
                ? data.optInt("latestVersionCode", minVer)
                : data.optInt("latest_version_code", minVer);
        String updateUrl = clean(data, "updateUrl", clean(data, "update_url", ""));
        String updateMessage = clean(data, "updateMessage", clean(data, "update_message", ""));
        boolean maint = data.has("maintenanceMode")
                ? data.optBoolean("maintenanceMode", false)
                : data.optBoolean("maintenance_mode", false);
        String msg = clean(data, "maintenanceMessage", clean(data, "maintenance_message", ""));
        String eta = clean(data, "maintenanceEta", clean(data, "maintenance_eta", ""));
        long maintStartedAt = data.has("maintenanceStartedAt")
                ? data.optLong("maintenanceStartedAt", 0L)
                : data.optLong("maintenance_started_at", 0L);
        long maintStart = data.has("maintenanceStartAt")
                ? data.optLong("maintenanceStartAt", 0L)
                : data.optLong("maintenance_start_at", 0L);
        long maintEnd = data.has("maintenanceEndAt")
                ? data.optLong("maintenanceEndAt", 0L)
                : data.optLong("maintenance_end_at", 0L);
        String bannerType = clean(data, "maintenanceBannerType", clean(data, "maintenance_banner_type", "info"));
        boolean adminBypass = data.has("maintenanceAdminBypass")
                ? data.optBoolean("maintenanceAdminBypass", true)
                : data.optBoolean("maintenance_admin_bypass", true);
        String pub = clean(data, "defaultPublishMode", clean(data, "default_publish_mode", "draft"));
        String chName = clean(data, "announcementChannelName", clean(data, "announcement_channel_name", "Announcements"));
        String chAvatar = clean(data, "announcementChannelAvatarUrl", clean(data, "announcement_channel_avatar_url", ""));
        String chAvatarEmoji = clean(data, "announcementChannelAvatarEmoji", clean(data, "announcement_channel_avatar_emoji", ""));
        String tgChannel = clean(data, "officialTelegramChannelUsername", clean(data, "official_telegram_channel_username", ""));
        String tgSupport = clean(data, "officialTelegramSupportUsername", clean(data, "official_telegram_support_username", ""));
        String aiProvider = "gemini";
        String aiModel = EveAdminModels.AppConfigModel.normalizeGeminiModel(
                clean(data, "aiModel", clean(data, "ai_model", "")));
        String aiThinkingLevel = EveAdminModels.AppConfigModel.normalizeThinkingLevel(
                clean(data, "aiThinkingLevel", clean(data, "ai_thinking_level", "medium")));
        int aiTimeoutMs = data.has("aiTimeoutMs")
                ? data.optInt("aiTimeoutMs", 45000)
                : data.optInt("ai_timeout_ms", 45000);
        Map<String, Boolean> secrets = new java.util.LinkedHashMap<>();
        JSONObject secObj = data.optJSONObject("configuredSecrets");
        if (secObj != null && secObj.has("gemini")) {
            secrets.put("gemini", secObj.optBoolean("gemini", false));
        }
        long updatedAt = data.has("updatedAt")
                ? data.optLong("updatedAt", 0L)
                : data.optLong("updated_at", 0L);
        String updatedBy = clean(data, "updatedBy", clean(data, "updated_by", ""));
        JSONObject lbThemeObj = data.optJSONObject("leaderboardTheme");
        if (lbThemeObj == null) {
            lbThemeObj = data.optJSONObject("leaderboard_theme");
        }
        org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme lbTheme =
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.fromJson(lbThemeObj);

        String maintAvatarUrl = clean(data, "maintenanceAvatarUrl", clean(data, "maintenance_avatar_url", ""));
        String maintAvatarEmoji = clean(data, "maintenanceAvatarEmoji", clean(data, "maintenance_avatar_emoji", ""));
        boolean hasPoolKey = data.has("maintenanceAvatarPool") || data.has("maintenance_avatar_pool");
        JSONArray maintPoolArr = data.optJSONArray("maintenanceAvatarPool");
        if (maintPoolArr == null) {
            maintPoolArr = data.optJSONArray("maintenance_avatar_pool");
        }
        List<String> maintPool;
        if (maintPoolArr != null) {
            List<String> rawPool = new ArrayList<>(maintPoolArr.length());
            for (int i = 0; i < maintPoolArr.length(); i++) {
                String v = maintPoolArr.optString(i, "");
                if (v != null && !v.trim().isEmpty()) {
                    rawPool.add(v.trim());
                }
            }
            maintPool = org.telegram.ui.eve.auth.EveBackendClient.AppConfigResult.normalizeMaintenanceAvatarPool(rawPool, maintAvatarEmoji);
        } else if (hasPoolKey) {
            maintPool = java.util.Collections.emptyList();
        } else {
            maintPool = org.telegram.ui.eve.auth.EveBackendClient.AppConfigResult.normalizeMaintenanceAvatarPool(null, maintAvatarEmoji);
        }
        if (maintAvatarEmoji.isEmpty() && !maintPool.isEmpty()) {
            maintAvatarEmoji = maintPool.get(0);
        }
        String maintTimerStyle = clean(data, "maintenanceTimerStyle", clean(data, "maintenance_timer_style", "minimal_bold"));
        boolean showRankDelta = data.has("showLeaderboardRankDelta")
                ? data.optBoolean("showLeaderboardRankDelta", true)
                : (data.has("show_leaderboard_rank_delta") ? data.optInt("show_leaderboard_rank_delta", 1) != 0 : true);

        return new EveAdminModels.AppConfigModel(
                minVer, latestVer, updateUrl, updateMessage,
                maint, msg, eta, maintStartedAt, maintStart, maintEnd, bannerType, adminBypass,
                pub, chName, chAvatar, chAvatarEmoji,
                tgChannel, tgSupport,
                aiProvider, aiModel, aiThinkingLevel, aiTimeoutMs,
                secrets, updatedAt, updatedBy, lbTheme, maintAvatarUrl, maintAvatarEmoji, maintPool, maintTimerStyle,
                showRankDelta);
    }

    public static List<EveAdminModels.GenerationJobItem> parseGenerationJobList(JSONArray arr) {
        List<EveAdminModels.GenerationJobItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.GenerationJobItem(
                    clean(o, "id", ""),
                    clean(o, "exam_id", clean(o, "examId", "")),
                    clean(o, "status", ""),
                    o.optInt("retryable", 0) == 1 || o.optBoolean("retryable", false),
                    clean(o, "error_category", clean(o, "errorCategory", "")),
                    o.optLong("started_at", o.optLong("startedAt", 0L))
            ));
        }
        return out;
    }

    public static EveAdminModels.GlobalSearchResult parseGlobalSearchResult(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.GlobalSearchResult("", null, null, null, null, null);
        }
        return new EveAdminModels.GlobalSearchResult(
                clean(data, "query", ""),
                EveAdminUserModels.parseStudentList(data.optJSONArray("students")),
                EveAdminExamModels.parseExamList(data.optJSONArray("exams")),
                EveAdminExamModels.parseGeneratedTestList(data.optJSONArray("generatedTests")),
                EveAdminExamModels.parseQuestionList(data.optJSONArray("questions")),
                EveAdminContentModels.parseBroadcastList(data.optJSONArray("broadcasts"))
        );
    }

    public static EveAdminModels.IncidentsBoardData parseIncidentsBoard(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.IncidentsBoardData(0, null, 0, 0, 0, "", 0L, "idle", "", 0, 0, 0, null, null);
        }
        JSONObject usage = data.optJSONObject("apiUsage");
        JSONObject cron = data.optJSONObject("cronStatus");
        List<EveAdminModels.CrashSignatureItem> crashes = parseCrashSignatureList(data.optJSONArray("topCrashes"));
        List<EveAdminModels.GenerationErrorItem> errors = new ArrayList<>();
        JSONArray errArr = data.optJSONArray("generationErrors");
        if (errArr != null) {
            for (int i = 0; i < errArr.length(); i++) {
                JSONObject o = errArr.optJSONObject(i);
                if (o == null) continue;
                errors.add(new EveAdminModels.GenerationErrorItem(
                        clean(o, "examId", ""),
                        clean(o, "examName", ""),
                        clean(o, "category", ""),
                        clean(o, "status", "failed"),
                        clean(o, "error", ""),
                        o.optLong("timestamp", 0L)
                ));
            }
        }
        List<EveAdminModels.GenerationJobItem> jobs = parseGenerationJobList(data.optJSONArray("failedJobs"));
        return new EveAdminModels.IncidentsBoardData(
                data.optInt("openCrashesCount", crashes.size()),
                crashes,
                usage != null ? usage.optInt("geminiCalls", 0) : 0,
                usage != null ? usage.optInt("geminiSuccessfulCalls", 0) : 0,
                usage != null ? usage.optInt("geminiFailedCalls", 0) : 0,
                usage != null ? clean(usage, "yearMonth", "") : "",
                cron != null ? cron.optLong("lastRunAt", 0L) : 0L,
                cron != null ? clean(cron, "lastStatus", "idle") : "idle",
                cron != null ? clean(cron, "lastMessage", "") : "",
                cron != null ? cron.optInt("autoGenExamsCount", 0) : 0,
                cron != null ? cron.optInt("pendingScheduledBroadcasts", 0) : 0,
                cron != null ? cron.optInt("staleLeasesCount", 0) : 0,
                errors,
                jobs
        );
    }

    public static EveAdminModels.CsvExportBundle parseCsvExportBundle(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.CsvExportBundle("", "export.csv", "", 0);
        }
        return new EveAdminModels.CsvExportBundle(
                clean(data, "type", ""),
                clean(data, "filename", "export.csv"),
                clean(data, "csv", ""),
                data.optInt("rowCount", 0)
        );
    }

    public static List<EveAdminModels.WeakTopicItem> parseWeakTopicsList(JSONArray arr) {
        List<EveAdminModels.WeakTopicItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.WeakTopicItem(
                    clean(o, "topic", "General"),
                    o.optInt("totalAnswers", 0),
                    o.optInt("correctCount", 0),
                    o.optInt("wrongCount", 0),
                    o.optInt("unattemptedCount", 0),
                    o.optDouble("accuracyPct", 0.0),
                    o.optDouble("wrongRatePct", 0.0),
                    o.optDouble("avgTimeSeconds", 0.0)
            ));
        }
        return out;
    }

    public static EveAdminModels.FunnelAnalyticsData parseFunnelAnalytics(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.FunnelAnalyticsData(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
        List<EveAdminModels.ExamFunnelItem> perExam = new ArrayList<>();
        JSONArray perArr = data.optJSONArray("perExamFunnel");
        if (perArr != null) {
            for (int i = 0; i < perArr.length(); i++) {
                JSONObject o = perArr.optJSONObject(i);
                if (o == null) continue;
                perExam.add(new EveAdminModels.ExamFunnelItem(
                        clean(o, "examId", ""),
                        clean(o, "examName", ""),
                        o.optInt("sessionsStarted", 0),
                        o.optInt("completedAttempts", 0),
                        o.optDouble("completionRatePct", 0.0)
                ));
            }
        }
        return new EveAdminModels.FunnelAnalyticsData(
                data.optInt("totalUsers", 0),
                data.optInt("totalStudents", 0),
                data.optInt("studentsStarted", 0),
                data.optInt("studentsCompleted", 0),
                data.optInt("repeatStudents", 0),
                data.optInt("activeStudents7d", 0),
                data.optInt("activeStudents30d", 0),
                data.optInt("totalSessionsStarted", 0),
                data.optInt("totalCompletedAttempts", 0),
                data.optInt("abandonedSessions", 0),
                data.optDouble("activationRatePct", 0.0),
                data.optDouble("sessionCompletionRatePct", 0.0),
                data.optDouble("repeatAttemptRatePct", 0.0),
                data.optDouble("retention7dPct", 0.0),
                data.optDouble("retention30dPct", 0.0),
                perExam
        );
    }

    public static List<EveAdminModels.QuestionQualityItem> parseQuestionQualityList(JSONArray arr) {
        List<EveAdminModels.QuestionQualityItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            JSONArray flagsArr = o.optJSONArray("flags");
            StringBuilder flagsSb = new StringBuilder();
            if (flagsArr != null) {
                for (int f = 0; f < flagsArr.length(); f++) {
                    String raw = flagsArr.optString(f, "").trim();
                    if (raw.isEmpty()) continue;
                    String label;
                    if ("student_flagged".equals(raw)) label = "Flagged";
                    else if ("high_error_rate".equals(raw)) label = "High Error";
                    else if ("frequently_skipped".equals(raw)) label = "Skipped";
                    else if ("anomaly_too_fast".equals(raw)) label = "Too Fast";
                    else label = raw.replace('_', ' ');
                    if (flagsSb.length() > 0) flagsSb.append(" • ");
                    flagsSb.append(label);
                }
            }
            out.add(new EveAdminModels.QuestionQualityItem(
                    clean(o, "questionId", ""),
                    clean(o, "examId", ""),
                    clean(o, "examName", ""),
                    o.optInt("questionNumber", 0),
                    clean(o, "questionText", ""),
                    clean(o, "topic", "General"),
                    o.optInt("attempts", 0),
                    o.optInt("wrongCount", 0),
                    o.optInt("unattemptedCount", 0),
                    o.optDouble("accuracyPct", 0.0),
                    o.optDouble("errorRatePct", 0.0),
                    o.optDouble("skipRatePct", 0.0),
                    o.optDouble("avgTimeSeconds", 0.0),
                    o.optInt("reportCount", 0),
                    o.optInt("openReportCount", 0),
                    flagsSb.toString(),
                    o.optDouble("severityScore", 0.0)
            ));
        }
        return out;
    }

    private static List<EveAdminModels.GapExamItem> parseGapExamList(JSONArray arr) {
        List<EveAdminModels.GapExamItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.GapExamItem(
                    clean(o, "id", ""),
                    clean(o, "examName", ""),
                    clean(o, "category", "Other"),
                    clean(o, "error", "")
            ));
        }
        return out;
    }

    public static EveAdminModels.ContentGapsData parseContentGaps(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.ContentGapsData(0, 0, 0, 0, 0, 0, null, null, null, null);
        }
        return new EveAdminModels.ContentGapsData(
                data.optInt("totalActiveExams", 0),
                data.optInt("missingSyllabusCount", 0),
                data.optInt("zeroQuestionBankCount", 0),
                data.optInt("failedGenerationCount", 0),
                data.optInt("zeroAttemptsCount", 0),
                data.optInt("pendingReviewTestsCount", 0),
                parseGapExamList(data.optJSONArray("missingSyllabus")),
                parseGapExamList(data.optJSONArray("zeroQuestionBank")),
                parseGapExamList(data.optJSONArray("failedGeneration")),
                parseGapExamList(data.optJSONArray("zeroAttempts"))
        );
    }

    public static EveAdminModels.RevenueAnalyticsData parseRevenueAnalytics(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.RevenueAnalyticsData("INR", 0L, 0L, 0L, 0, 0, 0, 0, 0, 0.0, 0, 0, 0);
        }
        List<EveAdminModels.DailyRevenuePoint> daily14 = new ArrayList<>();
        JSONArray dailyArr = data.optJSONArray("daily14dBreakdown");
        if (dailyArr != null) {
            for (int i = 0; i < dailyArr.length(); i++) {
                JSONObject o = dailyArr.optJSONObject(i);
                if (o == null) continue;
                daily14.add(new EveAdminModels.DailyRevenuePoint(
                        clean(o, "date", ""),
                        o.optLong("revenueInr", 0L),
                        o.optInt("paidCount", 0)
                ));
            }
        }
        long last7 = data.optLong("last7dRevenueInr", 0L);
        return new EveAdminModels.RevenueAnalyticsData(
                clean(data, "currency", "INR"),
                data.optLong("grossRevenueInr", 0L),
                last7,
                data.optLong("last14dRevenueInr", last7),
                data.optLong("last30dRevenueInr", 0L),
                data.optInt("totalOrders", 0),
                data.optInt("paidOrdersCount", 0),
                data.optInt("failedOrdersCount", 0),
                data.optInt("pendingOrdersCount", 0),
                data.optInt("refundedOrdersCount", 0),
                data.optDouble("orderSuccessRatePct", 0.0),
                data.optInt("activeSubscribers", 0),
                data.optInt("lifetimeSubscribers", 0),
                data.optInt("expiringSoon7d", 0),
                daily14
        );
    }

    public static EveAdminModels.DeploymentStatus parseDeploymentStatus(JSONObject o) {
        if (o == null) {
            return null;
        }
        return new EveAdminModels.DeploymentStatus(
                clean(o, "workerVersion", "live"),
                clean(o, "latestMigration", ""),
                o.optInt("appliedMigrationsCount", 0),
                clean(o, "activeAiModel", ""),
                clean(o, "activeAiThinkingLevel", "medium"),
                o.optLong("checkedAt", 0L)
        );
    }

    public static List<EveAdminModels.OperationTimelineEntry> parseOperationTimelineList(JSONArray arr) {
        List<EveAdminModels.OperationTimelineEntry> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.OperationTimelineEntry(
                    clean(o, "id", ""),
                    clean(o, "category", "admin_action"),
                    clean(o, "severity", "info"),
                    clean(o, "title", ""),
                    clean(o, "subtitle", ""),
                    o.optLong("timestamp", 0L),
                    clean(o, "actorOrSource", ""),
                    clean(o, "targetId", "")
            ));
        }
        return out;
    }
}
