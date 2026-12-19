package org.telegram.ui.eve.admin;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;

/**
 * Domain repository for Dashboard aggregation, App Config, Analytics, Audit Log,
 * Crash Signatures, Security Events, API Usage, System Health, and Generation Jobs.
 */
public final class EveAdminSystemRepository {

    private final EveAdminRepoCore core;
    private final EveAdminStudentsRepository studentsRepo;
    private final EveAdminRevenueRepository revenueRepo;
    private final EveAdminContentRepository contentRepo;

    EveAdminSystemRepository(
            EveAdminRepoCore core,
            EveAdminStudentsRepository studentsRepo,
            EveAdminRevenueRepository revenueRepo,
            EveAdminContentRepository contentRepo) {
        this.core = core;
        this.studentsRepo = studentsRepo;
        this.revenueRepo = revenueRepo;
        this.contentRepo = contentRepo;
    }

    public void prewarmCacheAsync() {
        core.runOnBackgroundQueue(() -> {
            getCachedSnapshot();
            getCachedAppConfig();
        });
    }

    public EveAdminModels.DashboardSnapshot getCachedSnapshot() {
        EveAdminModels.DashboardSnapshot memory = core.cachedSnapshot;
        if (memory != null) {
            boolean stale = (System.currentTimeMillis() - core.cachedSnapshotAtMs) > EveAdminRepoCore.DASHBOARD_STALE_AFTER_MS;
            return stale != memory.isStale || !memory.isFromCache ? memory.asCacheCopy(stale) : memory;
        }
        if (EveAdminRepoCore.isMainThread()) {
            prewarmCacheAsync();
            return null;
        }
        EveAdminModels.DashboardSnapshot disk = readPersistedSnapshot();
        if (disk != null) {
            core.cachedSnapshot = disk;
            core.cachedSnapshotAtMs = disk.loadedAtMs;
        }
        return disk;
    }

    public EveAdminModels.DashboardSnapshot loadDashboardSnapshot(String token) throws EveBackendClient.BackendException {
        long startNs = System.nanoTime();
        try {
            JSONObject root = core.client.getJsonRoot("/api/admin/dashboard", token);
            JSONObject data = root != null ? root.optJSONObject("data") : null;
            if (data != null && data.optJSONObject("adminProfile") != null) {
                long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
                EveAdminModels.DashboardSnapshot unified = EveAdminModels.DashboardSnapshot.fromDashboardJson(data, elapsedMs);
                if (unified != null) {
                    return unified;
                }
            }
        } catch (EveBackendClient.BackendException e) {
            // Propagate auth failures immediately; fall back only if aggregated route is unavailable on an older deployment.
            if (e.httpStatus != 404 && e.httpStatus != 405 && e.httpStatus != 501) {
                throw e;
            }
        }
        return loadDashboardLegacyParallel(token, startNs);
    }

    private EveAdminModels.DashboardSnapshot loadDashboardLegacyParallel(String token, long startNs) throws EveBackendClient.BackendException {
        Future<EveAdminModels.AdminProfile> meFuture = core.executor.submit(() -> studentsRepo.fetchAdminMe(token));
        Future<List<EveAdminModels.AdminExamItem>> examsFuture = core.executor.submit(() ->
                EveAdminModels.AdminExamItem.parseList(core.client.fetchExamsJson(token)));
        Future<List<EveAdminModels.AdminGeneratedTestItem>> testsFuture = core.executor.submit(() ->
                EveAdminModels.AdminGeneratedTestItem.parseList(core.client.fetchGeneratedTestsJson(token, null)));

        final EveAdminModels.AdminProfile profile;
        try {
            profile = meFuture.get();
        } catch (Exception ex) {
            throw EveAdminRepoCore.unwrapBackendException(ex, "/api/admin/me");
        }

        final List<String> partialWarnings = new ArrayList<>();
        List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
        List<EveAdminModels.AdminGeneratedTestItem> tests = Collections.emptyList();
        try {
            exams = examsFuture.get();
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Exams summary query failed", ex);
            partialWarnings.add("Exams summary unavailable");
        }
        try {
            tests = testsFuture.get();
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Generated tests query failed", ex);
            partialWarnings.add("Generated tests count unavailable");
        }

        int publishedExams = 0;
        int draftExams = 0;
        int pausedExams = 0;
        int archivedExams = 0;
        for (EveAdminModels.AdminExamItem exam : exams) {
            if (exam.isPaused()) {
                pausedExams++;
            } else if (exam.isDraft()) {
                draftExams++;
            } else if (exam.isArchived()) {
                archivedExams++;
            } else {
                publishedExams++;
            }
        }

        int liveTests = 0;
        int pendingReviewTests = 0;
        int draftTests = 0;
        for (EveAdminModels.AdminGeneratedTestItem test : tests) {
            if (test.isLive()) {
                liveTests++;
            } else {
                draftTests++;
                if (!test.isRejected() && !"paused".equalsIgnoreCase(test.status)) {
                    pendingReviewTests++;
                }
            }
        }

        Future<JSONObject> userStatsFuture = core.executor.submit(() -> {
            if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_USERS)) return null;
            return core.client.getJsonRoot("/api/admin/stats/users", token).optJSONObject("data");
        });
        Future<JSONArray> examAnalyticsFuture = core.executor.submit(() -> {
            if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) return null;
            return core.client.getJsonRoot("/api/admin/analytics/exams", token).optJSONArray("data");
        });
        Future<List<EveAdminModels.AuditLogEntry>> logsFuture = core.executor.submit(() -> {
            if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) return new ArrayList<>();
            JSONArray logs = core.client.getJsonRoot("/api/admin/audit-log?limit=5", token).optJSONArray("data");
            return EveAdminModels.AuditLogEntry.parseList(logs);
        });
        Future<List<EveAdminModels.PaymentTransactionItem>> txFuture = core.executor.submit(() -> {
            if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM)) return Collections.emptyList();
            return revenueRepo.fetchTransactions(token, 100, "");
        });
        Future<Integer> premiumCountFuture = core.executor.submit(() -> {
            if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM)) return 0;
            return revenueRepo.fetchPremiumUsers(token).size();
        });
        Future<Integer> pendingReportsFuture = core.executor.submit(() -> {
            if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK)) return 0;
            int count = 0;
            for (EveAdminModels.QuestionReportItem r : contentRepo.fetchReports(token, null)) {
                if ("pending".equalsIgnoreCase(r.status)) count++;
            }
            return count;
        });

        int totalStudents = 0;
        int activeStudents = 0;
        int totalAttempts = 0;
        double scoreSum = 0.0;
        int scoreCount = 0;
        List<EveAdminModels.AuditLogEntry> recentActions = new ArrayList<>();
        int totalTransactions = 0;
        int paidTransactions = 0;
        int pendingTransactions = 0;
        long totalRevenueInr = 0;
        int activePremiumUsers = 0;
        int pendingReports = 0;

        try {
            JSONObject userStats = userStatsFuture.get();
            if (userStats != null) {
                totalStudents = userStats.optInt("totalUsers", 0);
                activeStudents = userStats.optInt("onlineUsers", 0);
            }
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Student counts query failed", ex);
            partialWarnings.add("Student counts unavailable");
        }
        try {
            JSONArray examAnalytics = examAnalyticsFuture.get();
            if (examAnalytics != null) {
                for (int i = 0; i < examAnalytics.length(); i++) {
                    JSONObject row = examAnalytics.optJSONObject(i);
                    if (row != null) {
                        int count = row.optInt("attemptCount", 0);
                        totalAttempts += count;
                        if (count > 0 && row.has("averageScore")) {
                            scoreSum += row.optDouble("averageScore", 0.0) * count;
                            scoreCount += count;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Exam analytics query failed", ex);
            partialWarnings.add("Exam analytics unavailable");
        }
        try {
            recentActions = logsFuture.get();
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Audit log preview query failed", ex);
            partialWarnings.add("Audit log preview unavailable");
        }
        try {
            List<EveAdminModels.PaymentTransactionItem> txList = txFuture.get();
            totalTransactions = txList.size();
            for (EveAdminModels.PaymentTransactionItem tx : txList) {
                if ("PAID".equalsIgnoreCase(tx.status)) {
                    paidTransactions++;
                    totalRevenueInr += tx.amount;
                } else if ("PENDING".equalsIgnoreCase(tx.status)) {
                    pendingTransactions++;
                }
            }
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Payment summary query failed", ex);
            partialWarnings.add("Payment summary unavailable");
        }
        try {
            activePremiumUsers = premiumCountFuture.get();
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Premium count query failed", ex);
            partialWarnings.add("Premium subscriber count unavailable");
        }
        try {
            pendingReports = pendingReportsFuture.get();
        } catch (Exception ex) {
            EveErrorReporter.report("EveAdminSystemRepository.dashboard", "Moderation count query failed", ex);
            partialWarnings.add("Moderation count unavailable");
        }

        double averageScorePct = scoreCount > 0 ? (scoreSum / scoreCount) : 0.0;
        long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);

        return new EveAdminModels.DashboardSnapshot(
                profile,
                totalStudents,
                activeStudents,
                exams.size(),
                publishedExams,
                draftExams,
                pausedExams,
                archivedExams,
                tests.size(),
                liveTests,
                pendingReviewTests,
                draftTests,
                totalAttempts,
                totalAttempts,
                totalTransactions,
                paidTransactions,
                totalRevenueInr,
                pendingTransactions,
                activePremiumUsers,
                pendingReports,
                averageScorePct,
                false,
                false,
                0L,
                1,
                exams,
                tests,
                recentActions,
                false,
                false,
                partialWarnings,
                System.currentTimeMillis(),
                elapsedMs
        );
    }

    void persistSnapshot(EveAdminModels.DashboardSnapshot snapshot) {
        if (snapshot == null || snapshot.adminProfile == null) return;
        String email = snapshot.adminProfile.email != null ? snapshot.adminProfile.email.trim().toLowerCase(Locale.US) : "";
        if (email.isEmpty()) return;
        String serialized = snapshot.toCacheJson().toString();
        try {
            EveAdminRepoCore.storage().saveKvCache("admin_dashboard_" + email, serialized, true);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminSystemRepository", "persistSnapshot failed", t);
        }
    }

    private EveAdminModels.DashboardSnapshot readPersistedSnapshot() {
        String email = EveAdminRepoCore.resolveCurrentEmailScope();
        if (email.isEmpty()) return null;
        String raw = "";
        try {
            raw = EveAdminRepoCore.storage().loadKvCache("admin_dashboard_" + email);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminSystemRepository", "readPersistedSnapshot cache read failed", t);
        }
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject json = new JSONObject(raw);
            EveAdminModels.DashboardSnapshot restored = EveAdminModels.DashboardSnapshot.fromDashboardJson(json, json.optLong("durationMs", 0L));
            if (restored == null) return null;
            boolean stale = (System.currentTimeMillis() - restored.loadedAtMs) > EveAdminRepoCore.DASHBOARD_STALE_AFTER_MS;
            return restored.asCacheCopy(stale);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminSystemRepository", "readPersistedSnapshot JSON parse failed", t);
            return null;
        }
    }

    public void loadInsightsOverviewAsync(EveAdminModels.AdminProfile profile, EveAdminRepository.ResultCallback<EveAdminRepository.InsightsBundle> callback) {
        core.withAdminToken(callback, token -> {
            Future<EveAdminModels.AppConfigModel> cfgFuture = core.executor.submit(() -> {
                try {
                    return fetchAppConfig(token);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminSystemRepository", "loadInsightsOverview appConfig failed", t);
                    return null;
                }
            });
            Future<List<EveAdminModels.SystemServiceStatus>> healthFuture = core.executor.submit(() -> {
                if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) {
                    return Collections.emptyList();
                }
                try {
                    return fetchSystemHealth(token);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminSystemRepository", "loadInsightsOverview systemHealth failed", t);
                    return Collections.emptyList();
                }
            });
            Future<List<EveAdminModels.GenerationJobItem>> jobsFuture = core.executor.submit(() -> {
                if (!EveAdminUiChrome.hasAnyRight(profile,
                        EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                        EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                        EveAdminModels.RIGHT_MANAGE_EXAMS)) {
                    return Collections.emptyList();
                }
                try {
                    return fetchFailedJobs(token);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminSystemRepository", "loadInsightsOverview failedJobs failed", t);
                    return Collections.emptyList();
                }
            });
            Future<EveAdminModels.FunnelAnalyticsData> funnelFuture = core.executor.submit(() -> {
                if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) {
                    return null;
                }
                try {
                    return fetchFunnelAnalytics(token);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminSystemRepository", "loadInsightsOverview funnel failed", t);
                    return null;
                }
            });
            Future<EveAdminModels.ContentGapsData> gapsFuture = core.executor.submit(() -> {
                if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS)) {
                    return null;
                }
                try {
                    return fetchContentGaps(token);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminSystemRepository", "loadInsightsOverview contentGaps failed", t);
                    return null;
                }
            });
            Future<EveAdminModels.RevenueAnalyticsData> revFuture = core.executor.submit(() -> {
                if (!EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM)) {
                    return null;
                }
                try {
                    return fetchRevenueAnalytics(token);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminSystemRepository", "loadInsightsOverview revenue failed", t);
                    return null;
                }
            });
            try {
                core.postSuccess(callback, new EveAdminRepository.InsightsBundle(
                        cfgFuture.get(),
                        healthFuture.get(),
                        jobsFuture.get(),
                        funnelFuture.get(),
                        gapsFuture.get(),
                        revFuture.get()));
            } catch (Exception ex) {
                throw EveAdminRepoCore.unwrapBackendException(ex, "/api/admin/system/health");
            }
        });
    }

    public EveAdminModels.AppConfigModel getCachedAppConfig() {
        Object mem = core.parsedMemoryCache.get("parsed:app_config");
        if (mem instanceof EveAdminModels.AppConfigModel) {
            return (EveAdminModels.AppConfigModel) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            prewarmCacheAsync();
            return null;
        }
        String raw = core.getSwrJson("app_config");
        if (raw.isEmpty()) return null;
        try {
            EveAdminModels.AppConfigModel parsed = EveAdminModels.AppConfigModel.fromJson(new JSONObject(raw));
            if (parsed != null) {
                core.parsedMemoryCache.put("parsed:app_config", parsed);
            }
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminSystemRepository", "getCachedAppConfig parse failed", t);
            return null;
        }
    }

    public EveAdminModels.AppConfigModel fetchAppConfig(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/app-config", token);
        JSONObject data = root.optJSONObject("data");
        if (data != null) core.putSwrJson("app_config", data.toString());
        EveAdminModels.AppConfigModel parsed = EveAdminModels.AppConfigModel.fromJson(data);
        if (parsed != null) {
            core.parsedMemoryCache.put("parsed:app_config", parsed);
        }
        return parsed;
    }

    public EveAdminModels.AppConfigModel updateAppConfigPatch(String token, JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject body = payload != null ? payload : new JSONObject();
        JSONObject root = core.client.putJsonRoot("/api/admin/config", token, body);
        JSONObject data = root.optJSONObject("data");
        core.invalidateConfigCaches();
        if (data != null) {
            core.putSwrJson("app_config", data.toString());
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().updateCachedAppConfig(data);
        }
        EveAdminModels.AppConfigModel parsed = EveAdminModels.AppConfigModel.fromJson(data);
        if (parsed != null) {
            core.parsedMemoryCache.put("parsed:app_config", parsed);
        }
        return parsed;
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveGlobalLeaderboardTheme(
            String token,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean applyToAllExams) throws EveBackendClient.BackendException {
        return saveGlobalLeaderboardTheme(token, theme, applyToAllExams, null, true);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveGlobalLeaderboardTheme(
            String token,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean applyToAllExams,
            @androidx.annotation.Nullable List<String> selectedExamIds,
            boolean updateGlobal) throws EveBackendClient.BackendException {
        return saveGlobalLeaderboardTheme(token, theme, applyToAllExams, selectedExamIds, updateGlobal, null);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveGlobalLeaderboardTheme(
            String token,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean applyToAllExams,
            @androidx.annotation.Nullable List<String> selectedExamIds,
            boolean updateGlobal,
            @androidx.annotation.Nullable Boolean showRankDelta) throws EveBackendClient.BackendException {
        org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme safeTheme =
                theme != null ? theme : org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY;
        JSONObject payload = new JSONObject();
        try {
            payload.put("leaderboardTheme", safeTheme.toJson());
            payload.put("applyToAllExams", applyToAllExams);
            payload.put("updateGlobal", updateGlobal);
            if (showRankDelta != null) {
                payload.put("showLeaderboardRankDelta", showRankDelta.booleanValue());
            }
            if (selectedExamIds != null && !selectedExamIds.isEmpty()) {
                org.json.JSONArray idsArr = new org.json.JSONArray();
                for (String id : selectedExamIds) {
                    if (id != null && !id.trim().isEmpty()) {
                        idsArr.put(id.trim());
                    }
                }
                if (idsArr.length() > 0) {
                    payload.put("examIds", idsArr);
                }
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/leaderboard-theme", token, payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saved =
                data != null && data.optJSONObject("leaderboardTheme") != null
                        ? org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.fromJson(data.optJSONObject("leaderboardTheme"))
                        : safeTheme;
        boolean hasSelected = selectedExamIds != null && !selectedExamIds.isEmpty();
        if (updateGlobal || showRankDelta != null) {
            core.invalidateConfigCaches();
            try {
                String prevRaw = core.getSwrJson("app_config");
                JSONObject cfgObj = !prevRaw.isEmpty() ? new JSONObject(prevRaw) : new JSONObject();
                if (updateGlobal) {
                    cfgObj.put("leaderboardTheme", saved.toJson());
                    cfgObj.put("leaderboard_theme", saved.toJson());
                }
                if (showRankDelta != null) {
                    cfgObj.put("showLeaderboardRankDelta", showRankDelta.booleanValue());
                    cfgObj.put("show_leaderboard_rank_delta", showRankDelta.booleanValue() ? 1 : 0);
                }
                core.putSwrJson("app_config", cfgObj.toString());
            } catch (Throwable ignored) {
            }
        }
        if (applyToAllExams || hasSelected) {
            core.invalidateExamAndTestCaches(null);
        }
        org.telegram.ui.eve.exams.EveExamRepository examRepo = org.telegram.ui.eve.exams.EveExamRepository.getInstance();
        if (updateGlobal || showRankDelta != null) {
            examRepo.onLeaderboardThemeUpdated(null, saved, applyToAllExams, showRankDelta);
        }
        if (hasSelected) {
            for (String targetId : selectedExamIds) {
                if (targetId != null && !targetId.trim().isEmpty()) {
                    examRepo.onLeaderboardThemeUpdated(targetId.trim(), saved, false, showRankDelta);
                }
            }
        }
        return saved;
    }

    public EveAdminModels.AppConfigModel updateAppConfig(
            String token,
            int minVersionCode,
            boolean maintenanceMode,
            String maintenanceMessage,
            String defaultPublishMode,
            String officialTelegramChannelUsername,
            String officialTelegramSupportUsername,
            String aiProvider,
            String aiModel) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("minimum_supported_version_code", Math.max(1, minVersionCode));
            payload.put("maintenance_mode", maintenanceMode);
            payload.put("maintenance_message", maintenanceMessage != null ? maintenanceMessage : "");
            payload.put("default_publish_mode", defaultPublishMode != null ? defaultPublishMode : "draft");
            if (officialTelegramChannelUsername != null) {
                payload.put("officialTelegramChannelUsername", officialTelegramChannelUsername.trim());
            }
            if (officialTelegramSupportUsername != null) {
                payload.put("officialTelegramSupportUsername", officialTelegramSupportUsername.trim());
            }
            if (aiProvider != null) {
                payload.put("aiProvider", "gemini");
            }
            if (aiModel != null) {
                payload.put("aiModel", aiModel.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        return updateAppConfigPatch(token, payload);
    }

    public List<EveAdminModels.AuditLogEntry> getCachedAuditLogs() {
        String raw = core.getSwrJson("audit_log");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            return EveAdminModels.AuditLogEntry.parseList(new JSONArray(raw));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminSystemRepository", "getCachedAuditLogs parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.AuditLogEntry> fetchAuditLogs(String token, int limit) throws EveBackendClient.BackendException {
        return fetchAuditLogs(token, limit, null);
    }

    public List<EveAdminModels.AuditLogEntry> fetchAuditLogs(String token, int limit, String targetUserId) throws EveBackendClient.BackendException {
        return fetchAuditLogsPage(token, limit, null, "all", null, null, "all", null, targetUserId).entries;
    }

    public EveAdminModels.AuditLogPage fetchAuditLogsPage(
            String token,
            int limit,
            @Nullable String cursor,
            @Nullable String category,
            @Nullable String adminEmail,
            @Nullable String type,
            @Nullable String range,
            @Nullable String q,
            @Nullable String targetUserId) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/audit-log?limit=").append(Math.max(1, Math.min(limit, 100)));
        if (cursor != null && !cursor.trim().isEmpty()) {
            path.append("&cursor=").append(EveAdminRepoCore.encode(cursor.trim()));
        }
        if (category != null && !category.trim().isEmpty() && !"all".equalsIgnoreCase(category.trim())) {
            path.append("&category=").append(EveAdminRepoCore.encode(category.trim().toLowerCase(Locale.US)));
        }
        if (adminEmail != null && !adminEmail.trim().isEmpty() && !"all".equalsIgnoreCase(adminEmail.trim())) {
            path.append("&admin=").append(EveAdminRepoCore.encode(adminEmail.trim().toLowerCase(Locale.US)));
        }
        if (type != null && !type.trim().isEmpty() && !"all".equalsIgnoreCase(type.trim())) {
            path.append("&type=").append(EveAdminRepoCore.encode(type.trim().toUpperCase(Locale.US)));
        }
        if (range != null && !range.trim().isEmpty() && !"all".equalsIgnoreCase(range.trim())) {
            path.append("&range=").append(EveAdminRepoCore.encode(range.trim().toLowerCase(Locale.US)));
        }
        if (q != null && !q.trim().isEmpty()) {
            path.append("&q=").append(EveAdminRepoCore.encode(q.trim()));
        }
        if (targetUserId != null && !targetUserId.trim().isEmpty()) {
            path.append("&targetId=").append(EveAdminRepoCore.encode(targetUserId.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        JSONArray arr = root != null ? root.optJSONArray("data") : null;
        boolean isDefaultFirstPage = (cursor == null || cursor.trim().isEmpty())
                && (targetUserId == null || targetUserId.trim().isEmpty())
                && (category == null || category.trim().isEmpty() || "all".equalsIgnoreCase(category.trim()))
                && (q == null || q.trim().isEmpty())
                && (adminEmail == null || adminEmail.trim().isEmpty());
        if (isDefaultFirstPage && arr != null) {
            core.putSwrJson("audit_log", arr.toString());
        }
        String nextCursor = root != null && !root.isNull("nextCursor") ? root.optString("nextCursor", "") : "";
        boolean hasMore = root != null && root.optBoolean("hasMore", false);
        return new EveAdminModels.AuditLogPage(
                EveAdminModels.AuditLogEntry.parseList(arr),
                nextCursor.isEmpty() ? null : nextCursor,
                hasMore);
    }

    public EveAdminModels.CsvExportBundle exportAuditLogsCsv(
            String token,
            @Nullable String category,
            @Nullable String adminEmail,
            @Nullable String type,
            @Nullable String range,
            @Nullable String q,
            @Nullable String targetUserId) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/audit-log/export");
        String sep = "?";
        if (category != null && !category.trim().isEmpty() && !"all".equalsIgnoreCase(category.trim())) {
            path.append(sep).append("category=").append(EveAdminRepoCore.encode(category.trim().toLowerCase(Locale.US)));
            sep = "&";
        }
        if (adminEmail != null && !adminEmail.trim().isEmpty() && !"all".equalsIgnoreCase(adminEmail.trim())) {
            path.append(sep).append("admin=").append(EveAdminRepoCore.encode(adminEmail.trim().toLowerCase(Locale.US)));
            sep = "&";
        }
        if (type != null && !type.trim().isEmpty() && !"all".equalsIgnoreCase(type.trim())) {
            path.append(sep).append("type=").append(EveAdminRepoCore.encode(type.trim().toUpperCase(Locale.US)));
            sep = "&";
        }
        if (range != null && !range.trim().isEmpty() && !"all".equalsIgnoreCase(range.trim())) {
            path.append(sep).append("range=").append(EveAdminRepoCore.encode(range.trim().toLowerCase(Locale.US)));
            sep = "&";
        }
        if (q != null && !q.trim().isEmpty()) {
            path.append(sep).append("q=").append(EveAdminRepoCore.encode(q.trim()));
            sep = "&";
        }
        if (targetUserId != null && !targetUserId.trim().isEmpty()) {
            path.append(sep).append("targetId=").append(EveAdminRepoCore.encode(targetUserId.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        return EveAdminModels.CsvExportBundle.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public int deleteAuditLogs(String token, String category) throws EveBackendClient.BackendException {
        String path = "/api/admin/audit-log";
        if (category != null && !category.trim().isEmpty() && !"all".equalsIgnoreCase(category.trim())) {
            path += "?category=" + EveAdminRepoCore.encode(category.trim().toLowerCase(Locale.US));
        }
        JSONObject root = core.client.deleteJsonRoot(path, token);
        core.invalidateSwrKey("audit_log");
        return root != null ? root.optInt("deletedCount", 0) : 0;
    }

    public List<EveAdminModels.ExamAnalyticsItem> getCachedExamAnalytics() {
        String raw = core.getSwrJson("exam_analytics");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            return EveAdminModels.ExamAnalyticsItem.parseList(new JSONArray(raw));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminSystemRepository", "getCachedExamAnalytics parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.ExamAnalyticsItem> fetchExamAnalytics(String token, int days) throws EveBackendClient.BackendException {
        return fetchExamAnalyticsScoped(token, null, false, days).items;
    }

    public EveAdminModels.ScopedExamAnalyticsBundle fetchExamAnalyticsScoped(
            String token,
            @Nullable String examId,
            boolean includeChildren,
            int days) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/analytics/exams");
        String sep = "?";
        if (days > 0) {
            path.append(sep).append("days=").append(days);
            sep = "&";
        }
        if (examId != null && !examId.trim().isEmpty()) {
            path.append(sep).append("examId=").append(EveAdminRepoCore.encode(examId.trim()));
            sep = "&";
            if (includeChildren) {
                path.append(sep).append("includeChildren=1");
            }
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        JSONArray arr = root != null ? root.optJSONArray("data") : null;
        if (days <= 0 && (examId == null || examId.trim().isEmpty()) && arr != null) {
            core.putSwrJson("exam_analytics", arr.toString());
        }
        return EveAdminSystemModels.parseScopedExamAnalyticsBundle(root);
    }

    public List<EveAdminModels.QuestionAnalyticsItem> fetchQuestionAnalytics(String token, String examId) throws EveBackendClient.BackendException {
        return fetchQuestionAnalytics(token, examId, false, 0);
    }

    public List<EveAdminModels.QuestionAnalyticsItem> fetchQuestionAnalytics(
            String token,
            @Nullable String examId,
            boolean includeChildren,
            int days) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/analytics/questions");
        String sep = "?";
        if (examId != null && !examId.trim().isEmpty()) {
            path.append(sep).append("examId=").append(EveAdminRepoCore.encode(examId.trim()));
            sep = "&";
            if (includeChildren) {
                path.append(sep).append("includeChildren=1");
            }
        }
        if (days > 0) {
            path.append(sep).append("days=").append(days);
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        JSONArray arr = root != null ? root.optJSONArray("data") : null;
        return EveAdminModels.QuestionAnalyticsItem.parseList(arr);
    }

    public List<EveAdminModels.WeakTopicItem> fetchWeakTopics(String token, String examId) throws EveBackendClient.BackendException {
        return fetchWeakTopics(token, examId, false, 0);
    }

    public List<EveAdminModels.WeakTopicItem> fetchWeakTopics(
            String token,
            @Nullable String examId,
            boolean includeChildren,
            int days) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/analytics/weak-topics");
        String sep = "?";
        if (examId != null && !examId.trim().isEmpty()) {
            path.append(sep).append("examId=").append(EveAdminRepoCore.encode(examId.trim()));
            sep = "&";
            if (includeChildren) {
                path.append(sep).append("includeChildren=1");
            }
        }
        if (days > 0) {
            path.append(sep).append("days=").append(days);
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.WeakTopicItem.parseList(data != null ? data.optJSONArray("topics") : null);
    }

    public EveAdminModels.FunnelAnalyticsData fetchFunnelAnalytics(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/analytics/funnel", token);
        return EveAdminModels.FunnelAnalyticsData.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public List<EveAdminModels.QuestionQualityItem> fetchQuestionQuality(String token, String examId, int limit) throws EveBackendClient.BackendException {
        return fetchQuestionQuality(token, examId, false, 0, limit);
    }

    public List<EveAdminModels.QuestionQualityItem> fetchQuestionQuality(
            String token,
            @Nullable String examId,
            boolean includeChildren,
            int days,
            int limit) throws EveBackendClient.BackendException {
        int clamped = Math.max(1, Math.min(100, limit));
        StringBuilder path = new StringBuilder("/api/admin/analytics/question-quality?limit=").append(clamped);
        if (examId != null && !examId.trim().isEmpty()) {
            path.append("&examId=").append(EveAdminRepoCore.encode(examId.trim()));
            if (includeChildren) {
                path.append("&includeChildren=1");
            }
        }
        if (days > 0) {
            path.append("&days=").append(days);
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.QuestionQualityItem.parseList(data != null ? data.optJSONArray("questions") : null);
    }

    public EveAdminModels.ContentGapsData fetchContentGaps(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/analytics/content-gaps", token);
        return EveAdminModels.ContentGapsData.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.RevenueAnalyticsData fetchRevenueAnalytics(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/analytics/revenue", token);
        return EveAdminModels.RevenueAnalyticsData.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public List<EveAdminModels.CrashSignatureItem> fetchCrashSignatures(String token, String status) throws EveBackendClient.BackendException {
        String st = status != null && !status.trim().isEmpty() ? status.trim().toLowerCase(Locale.US) : "open";
        JSONObject root = core.client.getJsonRoot("/api/admin/system/crashes?status=" + EveAdminRepoCore.encode(st), token);
        return EveAdminModels.CrashSignatureItem.parseList(root.optJSONArray("data"));
    }

    public EveAdminModels.CrashDetailBundle fetchCrashDetail(String token, String signature) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/system/crashes/" + EveAdminRepoCore.encode(signature), token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        if (data == null) {
            return new EveAdminModels.CrashDetailBundle(null, Collections.emptyList());
        }
        EveAdminModels.CrashSignatureItem sig = EveAdminModels.CrashSignatureItem.fromJson(data.optJSONObject("signature"));
        List<EveAdminModels.CrashIncidentItem> incidents = EveAdminModels.CrashIncidentItem.parseList(data.optJSONArray("incidents"));
        return new EveAdminModels.CrashDetailBundle(sig, incidents);
    }

    public void resolveCrashSignature(String token, String signature) throws EveBackendClient.BackendException {
        core.client.postJsonRoot("/api/admin/system/crashes/" + EveAdminRepoCore.encode(signature) + "/resolve", token, new JSONObject());
    }

    public void deleteCrashSignature(String token, String signature) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/admin/system/crashes/" + EveAdminRepoCore.encode(signature), token);
    }

    public EveAdminModels.SecurityEventsBundle fetchSecurityEvents(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/system/security-events", token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        if (data == null) {
            return new EveAdminModels.SecurityEventsBundle(Collections.emptyList(), 0, 0);
        }
        List<EveAdminModels.SecurityEventItem> events = EveAdminModels.SecurityEventItem.parseList(data.optJSONArray("events"));
        return new EveAdminModels.SecurityEventsBundle(
                events,
                data.optInt("securityCount", 0),
                data.optInt("errorCount", 0)
        );
    }

    public JSONObject exportExams(String token) throws EveBackendClient.BackendException {
        return core.client.getJsonRoot("/api/admin/export/exams?limit=50&offset=0", token).optJSONObject("data");
    }

    public List<EveAdminModels.SystemServiceStatus> fetchSystemHealth(String token) throws EveBackendClient.BackendException {
        return fetchSystemHealthBundle(token).services;
    }

    public EveAdminModels.SystemHealthBundle fetchSystemHealthBundle(String token) throws EveBackendClient.BackendException {
        return fetchSystemHealthBundle(token, false);
    }

    public EveAdminModels.SystemHealthBundle fetchSystemHealthBundle(String token, boolean forceRefresh) throws EveBackendClient.BackendException {
        String path = forceRefresh ? "/api/admin/system/health?refresh=1" : "/api/admin/system/health";
        JSONObject root = core.client.getJsonRoot(path, token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        List<EveAdminModels.SystemServiceStatus> list = new ArrayList<>();
        if (data != null) {
            String[] orderedKeys = new String[]{"worker", "database", "firebase_auth", "media_vault", "mcp", "fcm", "billing_cron"};
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String k : orderedKeys) {
                JSONObject item = data.optJSONObject(k);
                if (item != null) {
                    list.add(new EveAdminModels.SystemServiceStatus(
                            k,
                            item.optString("status", "unknown"),
                            item.optString("detail", ""),
                            item.has("latencyMs") ? item.optLong("latencyMs", -1L) : -1L,
                            item.optLong("checkedAt", 0L)));
                    seen.add(k);
                }
            }
            Iterator<String> keys = data.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("deployment".equals(k) || seen.contains(k)) continue;
                JSONObject item = data.optJSONObject(k);
                if (item != null) {
                    list.add(new EveAdminModels.SystemServiceStatus(
                            k,
                            item.optString("status", "unknown"),
                            item.optString("detail", ""),
                            item.has("latencyMs") ? item.optLong("latencyMs", -1L) : -1L,
                            item.optLong("checkedAt", 0L)));
                }
            }
        }
        JSONObject depObj = root != null ? root.optJSONObject("deployment") : null;
        if (depObj == null && data != null) {
            depObj = data.optJSONObject("deployment");
        }
        EveAdminModels.DeploymentStatus deployment = EveAdminModels.DeploymentStatus.fromJson(depObj);
        return new EveAdminModels.SystemHealthBundle(list, deployment);
    }

    public List<EveAdminModels.OperationTimelineEntry> fetchOperationsTimeline(String token, int limit, String category) throws EveBackendClient.BackendException {
        int clampedLimit = Math.max(1, Math.min(limit, 50));
        String cat = category != null && !category.trim().isEmpty() ? category.trim().toLowerCase(Locale.US) : "all";
        String path = "/api/admin/system/timeline?limit=" + clampedLimit + "&category=" + EveAdminRepoCore.encode(cat);
        JSONObject root = core.client.getJsonRoot(path, token);
        return EveAdminModels.OperationTimelineEntry.parseList(root != null ? root.optJSONArray("data") : null);
    }

    public List<EveAdminModels.GenerationJobItem> fetchFailedJobs(String token) throws EveBackendClient.BackendException {
        JSONObject data = core.client.getJsonRoot("/api/admin/system/operations?offset=0", token).optJSONObject("data");
        return EveAdminModels.GenerationJobItem.parseList(data != null ? data.optJSONArray("jobs") : null);
    }

    public EveAdminModels.GlobalSearchResult globalAdminSearch(String token, String query) throws EveBackendClient.BackendException {
        String q = query != null ? query.trim() : "";
        JSONObject root = core.client.getJsonRoot("/api/admin/search?q=" + EveAdminRepoCore.encode(q) + "&limit=10", token);
        return EveAdminModels.GlobalSearchResult.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.IncidentsBoardData fetchIncidentsBoard(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/system/incidents-board", token);
        return EveAdminModels.IncidentsBoardData.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.CsvExportBundle exportCsv(String token, String type) throws EveBackendClient.BackendException {
        String cleanType = type != null ? type.trim().toLowerCase(Locale.US) : "";
        JSONObject root = core.client.getJsonRoot("/api/admin/export/csv?type=" + EveAdminRepoCore.encode(cleanType), token);
        return EveAdminModels.CsvExportBundle.fromJson(root != null ? root.optJSONObject("data") : null);
    }
}
