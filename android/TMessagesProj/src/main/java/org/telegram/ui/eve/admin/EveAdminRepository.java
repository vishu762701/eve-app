package org.telegram.ui.eve.admin;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Authoritative EVE Admin Control Center repository facade backed by Cloudflare Worker + D1.
 * Delegates domain operations to {@link EveAdminExamsRepository}, {@link EveAdminStudentsRepository},
 * {@link EveAdminRevenueRepository}, {@link EveAdminContentRepository}, and {@link EveAdminSystemRepository}.
 */
public final class EveAdminRepository {

    public interface ResultCallback<T> {
        void onSuccess(T data);
        void onError(String message, int httpStatus);
    }

    public interface TokenWork {
        void run(String token) throws EveBackendClient.BackendException;
    }

    public static final class ExamsCatalogData {
        public final List<EveAdminModels.AdminExamItem> exams;
        public final List<EveAdminModels.AdminGeneratedTestItem> generatedTests;

        public ExamsCatalogData(List<EveAdminModels.AdminExamItem> exams, List<EveAdminModels.AdminGeneratedTestItem> generatedTests) {
            this.exams = exams != null ? exams : Collections.emptyList();
            this.generatedTests = generatedTests != null ? generatedTests : Collections.emptyList();
        }
    }

    public static final class InsightsBundle {
        public final EveAdminModels.AppConfigModel appConfig;
        public final List<EveAdminModels.SystemServiceStatus> serviceStatuses;
        public final List<EveAdminModels.GenerationJobItem> generationJobs;
        public final EveAdminModels.FunnelAnalyticsData funnel;
        public final EveAdminModels.ContentGapsData contentGaps;
        public final EveAdminModels.RevenueAnalyticsData revenue;

        public InsightsBundle(
                EveAdminModels.AppConfigModel appConfig,
                List<EveAdminModels.SystemServiceStatus> serviceStatuses,
                List<EveAdminModels.GenerationJobItem> generationJobs) {
            this(appConfig, serviceStatuses, generationJobs, null, null, null);
        }

        public InsightsBundle(
                EveAdminModels.AppConfigModel appConfig,
                List<EveAdminModels.SystemServiceStatus> serviceStatuses,
                List<EveAdminModels.GenerationJobItem> generationJobs,
                EveAdminModels.FunnelAnalyticsData funnel,
                EveAdminModels.ContentGapsData contentGaps,
                EveAdminModels.RevenueAnalyticsData revenue) {
            this.appConfig = appConfig;
            this.serviceStatuses = serviceStatuses != null ? serviceStatuses : Collections.emptyList();
            this.generationJobs = generationJobs != null ? generationJobs : Collections.emptyList();
            this.funnel = funnel;
            this.contentGaps = contentGaps;
            this.revenue = revenue;
        }
    }

    public static final class StudentsPageResult {
        public final List<EveAdminModels.AdminStudentItem> users;
        public final int totalCount;
        public final int premiumCount;
        public final int onlineCount;
        public final int bannedCount;
        public final String nextCursor;
        public final boolean hasMore;
        public final int matchingCount;

        public StudentsPageResult(
                List<EveAdminModels.AdminStudentItem> users,
                int totalCount,
                int premiumCount,
                int onlineCount,
                int bannedCount) {
            this(users, totalCount, premiumCount, onlineCount, bannedCount, "", false, totalCount);
        }

        public StudentsPageResult(
                List<EveAdminModels.AdminStudentItem> users,
                int totalCount,
                int premiumCount,
                int onlineCount,
                int bannedCount,
                String nextCursor,
                boolean hasMore,
                int matchingCount) {
            this.users = users != null ? users : Collections.emptyList();
            this.totalCount = totalCount;
            this.premiumCount = premiumCount;
            this.onlineCount = onlineCount;
            this.bannedCount = bannedCount;
            this.nextCursor = nextCursor != null ? nextCursor : "";
            this.hasMore = hasMore;
            this.matchingCount = Math.max(0, matchingCount);
        }
    }

    private static volatile EveAdminRepository instance;

    private final EveAdminRepoCore core;
    public final EveAdminExamsRepository exams;
    public final EveAdminStudentsRepository students;
    public final EveAdminRevenueRepository revenue;
    public final EveAdminContentRepository content;
    public final EveAdminSystemRepository system;

    private final Object dashboardLock = new Object();
    private final List<ResultCallback<EveAdminModels.DashboardSnapshot>> pendingDashboardCallbacks = new ArrayList<>();
    private boolean dashboardRefreshInFlight;

    public static EveAdminRepository getInstance() {
        EveAdminRepository current = instance;
        if (current == null) {
            synchronized (EveAdminRepository.class) {
                current = instance;
                if (current == null) {
                    current = new EveAdminRepository(new EveBackendClient());
                    instance = current;
                }
            }
        }
        return current;
    }

    public EveAdminRepository(EveBackendClient client) {
        this.core = new EveAdminRepoCore(client);
        this.exams = new EveAdminExamsRepository(core);
        this.students = new EveAdminStudentsRepository(core);
        this.revenue = new EveAdminRevenueRepository(core);
        this.content = new EveAdminContentRepository(core);
        this.system = new EveAdminSystemRepository(core, students, revenue, content);
    }

    public void prewarmCacheAsync() {
        system.prewarmCacheAsync();
        core.runOnBackgroundQueue(exams::getCachedExamsCatalog);
    }

    public EveAdminModels.DashboardSnapshot getCachedSnapshot() {
        return system.getCachedSnapshot();
    }

    public long getCachedSnapshotAtMs() {
        return core.cachedSnapshotAtMs;
    }

    public void invalidateCache() {
        core.invalidateMutationCaches();
    }

    public void clearOnAccountSwitch() {
        core.clearMemorySessionOnAccountSwitch();
    }

    public void clearOnSignOut() {
        core.clearAllCaches();
    }

    public void cancelDashboardCallback(ResultCallback<EveAdminModels.DashboardSnapshot> callback) {
        if (callback == null) return;
        synchronized (dashboardLock) {
            pendingDashboardCallbacks.remove(callback);
        }
    }

    public ExamsCatalogData getCachedExamsCatalog() {
        return exams.getCachedExamsCatalog();
    }

    public List<EveAdminModels.AdminGeneratedTestItem> getCachedGeneratedTests(String examId) {
        return exams.getCachedGeneratedTests(examId);
    }

    public void loadExamsCatalogAsync(ResultCallback<ExamsCatalogData> callback) {
        exams.loadExamsCatalogAsync(callback);
    }

    public List<EveAdminModels.AdminGeneratedTestItem> fetchGeneratedTests(String token, String examId) throws EveBackendClient.BackendException {
        return exams.fetchGeneratedTests(token, examId);
    }

    public void loadInsightsOverviewAsync(EveAdminModels.AdminProfile profile, ResultCallback<InsightsBundle> callback) {
        system.loadInsightsOverviewAsync(profile, callback);
    }

    public void loadDashboardAsync(ResultCallback<EveAdminModels.DashboardSnapshot> callback) {
        final boolean startRefresh;
        synchronized (dashboardLock) {
            if (callback != null && !pendingDashboardCallbacks.contains(callback)) {
                pendingDashboardCallbacks.add(callback);
            }
            if (dashboardRefreshInFlight) {
                startRefresh = false;
            } else {
                dashboardRefreshInFlight = true;
                startRefresh = true;
            }
        }
        if (!startRefresh) return;
        ResultCallback<EveAdminModels.DashboardSnapshot> dispatcher = new ResultCallback<EveAdminModels.DashboardSnapshot>() {
            @Override
            public void onSuccess(EveAdminModels.DashboardSnapshot data) {
                List<ResultCallback<EveAdminModels.DashboardSnapshot>> targets;
                synchronized (dashboardLock) {
                    dashboardRefreshInFlight = false;
                    targets = new ArrayList<>(pendingDashboardCallbacks);
                    pendingDashboardCallbacks.clear();
                }
                for (ResultCallback<EveAdminModels.DashboardSnapshot> target : targets) {
                    if (target != null) target.onSuccess(data);
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                List<ResultCallback<EveAdminModels.DashboardSnapshot>> targets;
                synchronized (dashboardLock) {
                    dashboardRefreshInFlight = false;
                    targets = new ArrayList<>(pendingDashboardCallbacks);
                    pendingDashboardCallbacks.clear();
                }
                for (ResultCallback<EveAdminModels.DashboardSnapshot> target : targets) {
                    if (target != null) target.onError(message, httpStatus);
                }
            }
        };
        core.withAdminToken(dispatcher, token -> {
            EveAdminModels.DashboardSnapshot snapshot = loadDashboardSnapshot(token);
            core.cachedSnapshot = snapshot;
            core.cachedSnapshotAtMs = snapshot != null ? snapshot.loadedAtMs : System.currentTimeMillis();
            system.persistSnapshot(snapshot);
            core.postSuccess(dispatcher, snapshot);
        });
    }

    public EveAdminModels.DashboardSnapshot loadDashboardSnapshot(String token) throws EveBackendClient.BackendException {
        return system.loadDashboardSnapshot(token);
    }

    public String createExamWithParent(
            String token, String examName, String category, int timeLimitMinutes, int questionCount,
            String testNumber, String negativeMarkingText, String publishMode, String generationPrompt,
            String parentExamId) throws EveBackendClient.BackendException {
        return exams.createExamWithParent(token, examName, category, timeLimitMinutes, questionCount,
                testNumber, negativeMarkingText, publishMode, generationPrompt, parentExamId);
    }

    public String createExamWithParent(
            String token, String examName, String category, int timeLimitMinutes, int questionCount,
            String testNumber, String negativeMarkingText, String publishMode, String generationPrompt,
            String parentExamId, String aiLanguage) throws EveBackendClient.BackendException {
        return exams.createExamWithParent(token, examName, category, timeLimitMinutes, questionCount,
                testNumber, negativeMarkingText, publishMode, generationPrompt, parentExamId, aiLanguage);
    }

    public String createExam(
            String token, String examName, String category, int timeLimitMinutes, int questionCount,
            String testNumber, String negativeMarkingText, String publishMode, String generationPrompt) throws EveBackendClient.BackendException {
        return exams.createExamWithParent(token, examName, category, timeLimitMinutes, questionCount,
                testNumber, negativeMarkingText, publishMode, generationPrompt, null);
    }

    public String createExam(
            String token, String examName, String category, int timeLimitMinutes, int questionCount,
            String testNumber, String negativeMarkingText, String publishMode, String generationPrompt,
            String aiLanguage) throws EveBackendClient.BackendException {
        return exams.createExamWithParent(token, examName, category, timeLimitMinutes, questionCount,
                testNumber, negativeMarkingText, publishMode, generationPrompt, null, aiLanguage);
    }

    public void updateExam(
            String token, String examId, String examName, String category, int timeLimitMinutes,
            int questionCount, String negativeMarkingText, String publishMode) throws EveBackendClient.BackendException {
        exams.updateExamSettings(token, examId, examName, category, timeLimitMinutes, questionCount,
                negativeMarkingText, publishMode, null, null, null);
    }

    public void updateExamSettings(
            String token, String examId, String examName, String category, int timeLimitMinutes,
            int questionCount, String negativeMarkingText, String publishMode,
            Map<String, Double> cutoffs, Boolean autoGenEnabled, String autoGenTime) throws EveBackendClient.BackendException {
        exams.updateExamSettings(token, examId, examName, category, timeLimitMinutes, questionCount,
                negativeMarkingText, publishMode, cutoffs, autoGenEnabled, autoGenTime);
    }

    public void updateExamSettings(
            String token, String examId, String examName, String category, int timeLimitMinutes,
            int questionCount, String negativeMarkingText, String publishMode,
            Map<String, Double> cutoffs, Boolean autoGenEnabled, String autoGenTime, String aiLanguage) throws EveBackendClient.BackendException {
        exams.updateExamSettings(token, examId, examName, category, timeLimitMinutes, questionCount,
                negativeMarkingText, publishMode, cutoffs, autoGenEnabled, autoGenTime, aiLanguage);
    }

    public EveAdminModels.ExamHealthSummary fetchExamHealth(String token, String examId) throws EveBackendClient.BackendException {
        return exams.fetchExamHealth(token, examId);
    }

    public void updateExamSyllabusOutline(String token, String examId, String syllabusOutline) throws EveBackendClient.BackendException {
        exams.updateExamSyllabusOutline(token, examId, syllabusOutline);
    }

    public JSONObject updateOfficialSyllabusUrl(String token, String examId, @Nullable String officialSyllabusUrl) throws EveBackendClient.BackendException {
        return exams.updateOfficialSyllabusUrl(token, examId, officialSyllabusUrl);
    }

    public void updateExamDifficulty(String token, String examId, String aiDifficulty) throws EveBackendClient.BackendException {
        exams.updateExamDifficulty(token, examId, aiDifficulty);
    }

    public JSONObject ingestExamSyllabusPdf(String token, String examId) throws EveBackendClient.BackendException {
        return exams.ingestExamSyllabusPdf(token, examId);
    }

    public void updateExamTopic(
            String token, String examId, String topicId, @Nullable String title, @Nullable String unitName,
            @Nullable Integer syllabusWeight, @Nullable Boolean isActive, @Nullable String difficultyOverride)
            throws EveBackendClient.BackendException {
        exams.updateExamTopic(token, examId, topicId, title, unitName, syllabusWeight, isActive, difficultyOverride);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveExamLeaderboardTheme(
            String token,
            String examId,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean resetToGlobal) throws EveBackendClient.BackendException {
        return exams.saveExamLeaderboardTheme(token, examId, theme, resetToGlobal);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveExamLeaderboardTheme(
            String token,
            String examId,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean resetToGlobal,
            @androidx.annotation.Nullable List<String> selectedExamIds) throws EveBackendClient.BackendException {
        return exams.saveExamLeaderboardTheme(token, examId, theme, resetToGlobal, selectedExamIds);
    }

    public JSONObject assembleTestFromBank(String token, String examId, int questionCount, String testNumber) throws EveBackendClient.BackendException {
        return exams.assembleTestFromBank(token, examId, questionCount, testNumber);
    }

    public void saveExamAiSettings(String token, String examId, String aiPrompt, String aiLanguage, String aiDifficulty) throws EveBackendClient.BackendException {
        exams.saveExamAiSettings(token, examId, aiPrompt, aiLanguage, aiDifficulty);
    }

    public void saveExamAiSettings(String token, String examId, String aiPrompt, String aiLanguage, String aiDifficulty, Integer easyEveryNTests) throws EveBackendClient.BackendException {
        exams.saveExamAiSettings(token, examId, aiPrompt, aiLanguage, aiDifficulty, easyEveryNTests);
    }

    public void saveExamAiSettings(String token, String examId, String aiPrompt, String aiLanguage, String aiDifficulty, Integer easyEveryNTests, @Nullable String customPromptNotes) throws EveBackendClient.BackendException {
        exams.saveExamAiSettings(token, examId, aiPrompt, aiLanguage, aiDifficulty, easyEveryNTests, customPromptNotes);
    }

    public void updateExamEasyEveryNTests(String token, String examId, int easyEveryNTests) throws EveBackendClient.BackendException {
        exams.updateExamEasyEveryNTests(token, examId, easyEveryNTests);
    }

    public List<EveAdminModels.ExamTopicItem> fetchExamTopics(String token, String examId) throws EveBackendClient.BackendException {
        return exams.fetchExamTopics(token, examId);
    }

    public EveAdminModels.ExamTopicItem createExamTopic(
            String token, String examId, String title, String unitName, int weight) throws EveBackendClient.BackendException {
        return exams.createExamTopic(token, examId, title, unitName, weight);
    }

    public void deleteExamTopic(String token, String examId, String topicId) throws EveBackendClient.BackendException {
        exams.deleteExamTopic(token, examId, topicId);
    }

    public void reorderExamTopics(String token, String examId, List<String> orderedIds) throws EveBackendClient.BackendException {
        exams.reorderExamTopics(token, examId, orderedIds);
    }

    public EveAdminModels.QuestionFreshnessSummary fetchExamFreshness(String token, String examId) throws EveBackendClient.BackendException {
        return exams.fetchExamFreshness(token, examId);
    }

    public EveAdminModels.QuestionFreshnessSummary scanExamFreshness(String token, String examId) throws EveBackendClient.BackendException {
        return exams.scanExamFreshness(token, examId);
    }

    public EveAdminModels.QuestionFreshnessSummary resolveExamFreshness(
            String token, String examId, String questionId, String action) throws EveBackendClient.BackendException {
        return exams.resolveExamFreshness(token, examId, questionId, action);
    }

    public JSONObject uploadGeneratedTestAvatarImage(String token, String testId, byte[] imageBytes, String mimeType) throws EveBackendClient.BackendException {
        return exams.uploadGeneratedTestAvatarImage(token, testId, imageBytes, mimeType, null);
    }

    public JSONObject uploadGeneratedTestAvatarImage(String token, String testId, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return exams.uploadGeneratedTestAvatarImage(token, testId, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public JSONObject deleteGeneratedTestAvatar(String token, String testId) throws EveBackendClient.BackendException {
        return exams.deleteGeneratedTestAvatar(token, testId);
    }

    public void updateGeneratedTestKind(String token, String testId, String testKind, @Nullable String topicId) throws EveBackendClient.BackendException {
        exams.updateGeneratedTestKind(token, testId, testKind, topicId);
    }

    public void updateGeneratedTestStatus(String token, String testId, String status) throws EveBackendClient.BackendException {
        exams.updateGeneratedTestStatus(token, testId, status);
    }

    public void deleteGeneratedTest(String token, String testId) throws EveBackendClient.BackendException {
        exams.deleteGeneratedTest(token, testId);
    }

    public List<EveAdminModels.AdminQuestionItem> fetchQuestions(String token, String examId) throws EveBackendClient.BackendException {
        return exams.fetchQuestions(token, examId);
    }

    public String createQuestion(
            String token, String examId, String questionText, String optionA, String optionB,
            String optionC, String optionD, String correctAnswer, String explanation, String topic) throws EveBackendClient.BackendException {
        return exams.createQuestion(token, examId, questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic);
    }

    public void unpublishExamTests(String token, String examId) throws EveBackendClient.BackendException {
        exams.unpublishExamTests(token, examId);
    }

    public void scheduleGeneratedTest(String token, String testId, long availableFromMs) throws EveBackendClient.BackendException {
        exams.scheduleGeneratedTest(token, testId, availableFromMs);
    }

    public List<EveAdminModels.AdminQuestionItem> fetchGeneratedTestQuestions(String token, String testId) throws EveBackendClient.BackendException {
        return exams.fetchGeneratedTestQuestions(token, testId);
    }

    public int batchImportQuestions(String token, JSONArray questionsArray) throws EveBackendClient.BackendException {
        return exams.batchImportQuestions(token, questionsArray);
    }

    public EveAdminExamsRepository.BatchImportResult batchImportQuestionsChunk(
            String token,
            @Nullable String examId,
            @Nullable String batchId,
            int chunkIndex,
            JSONArray questionsArray) throws EveBackendClient.BackendException {
        return exams.batchImportQuestionsChunk(token, examId, batchId, chunkIndex, questionsArray);
    }

    public void updateQuestion(
            String token, String questionId, String examId, String questionText, String optionA,
            String optionB, String optionC, String optionD, String correctAnswer, String explanation, String topic) throws EveBackendClient.BackendException {
        exams.updateQuestion(token, questionId, examId, questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic);
    }

    public void deleteQuestion(String token, String questionId) throws EveBackendClient.BackendException {
        exams.deleteQuestion(token, questionId);
    }

    public StudentsPageResult getCachedStudentsDefault() {
        return students.getCachedStudentsDefault();
    }

    public StudentsPageResult searchStudentsWithSummary(String token, String query, String filter, int page, int pageSize) throws EveBackendClient.BackendException {
        return students.searchStudentsWithSummary(token, query, filter, page, pageSize);
    }

    public StudentsPageResult searchStudentsWithSummary(String token, String query, String filter, String category, String sort, int page, int pageSize) throws EveBackendClient.BackendException {
        return students.searchStudentsWithSummary(token, query, filter, category, sort, page, pageSize);
    }

    public StudentsPageResult searchStudentsCursor(
            String token, String query, String filter, String segment, String category, String pwdFilter, String sort, String cursor, int limit) throws EveBackendClient.BackendException {
        return students.searchStudentsCursor(token, query, filter, segment, category, pwdFilter, sort, cursor, limit);
    }

    public EveAdminModels.StudentsPresenceResult fetchVisiblePresence(String token, List<String> visibleIds) throws EveBackendClient.BackendException {
        return students.fetchVisiblePresence(token, visibleIds);
    }

    public List<EveAdminModels.AdminStudentItem> searchStudents(String token, String query, int page, int pageSize) throws EveBackendClient.BackendException {
        return students.searchStudentsWithSummary(token, query, "all", page, pageSize).users;
    }

    public void setStudentDisabled(String token, String userId, boolean disabled) throws EveBackendClient.BackendException {
        students.setStudentDisabled(token, userId, disabled);
    }

    public void setStudentDisabled(String token, String userId, boolean disabled, String reason) throws EveBackendClient.BackendException {
        students.setStudentDisabled(token, userId, disabled, reason);
    }

    public void setStudentDisabledWithNotify(String token, String userId, boolean disabled, String reason, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        students.setStudentDisabledWithNotify(token, userId, disabled, reason, notify, notifyTitle, notifyMessage);
    }

    public String revealStudentPhone(String token, String userId) throws EveBackendClient.BackendException {
        return students.revealStudentPhone(token, userId);
    }

    public EveAdminModels.AdminStudentItem updateStudentAdminMeta(
            String token, String userId, String category, Boolean pwd, boolean updatePwd, String adminNote, boolean updateAdminNote) throws EveBackendClient.BackendException {
        return students.updateStudentAdminMeta(token, userId, category, pwd, updatePwd, adminNote, updateAdminNote);
    }

    public JSONObject resetOrGrantAttempts(
            String token, String userId, String examId, int bonusAttempts, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        return students.resetOrGrantAttempts(token, userId, examId, bonusAttempts, notify, notifyTitle, notifyMessage);
    }

    public EveAdminModels.BulkPreviewResult previewBulkStudents(String token, List<String> ids, String action, JSONObject params) throws EveBackendClient.BackendException {
        return students.previewBulkStudents(token, ids, action, params);
    }

    public EveAdminModels.BulkExecuteResult executeBulkStudents(
            String token, String previewId, String idempotencyKey, boolean notify, String notifyTitle, String notifyMessage, boolean confirmLifetime) throws EveBackendClient.BackendException {
        return students.executeBulkStudents(token, previewId, idempotencyKey, notify, notifyTitle, notifyMessage, confirmLifetime);
    }

    public EveAdminModels.BulkPushChunkResult dispatchBulkPushChunk(
            String token, String batchId, List<String> userIds, String title, String message) throws EveBackendClient.BackendException {
        return students.dispatchBulkPushChunk(token, batchId, userIds, title, message);
    }

    public EveAdminModels.BulkUndoResult undoBulkBatch(String token, String batchId) throws EveBackendClient.BackendException {
        return students.undoBulkBatch(token, batchId);
    }

    public List<EveAdminModels.StudentAttemptItem> fetchStudentAttempts(String token, String userId) throws EveBackendClient.BackendException {
        return students.fetchStudentAttempts(token, userId);
    }

    public List<EveAdminModels.AuditLogEntry> fetchStudentAuditActions(String token, String userId) throws EveBackendClient.BackendException {
        return students.fetchStudentAuditActions(token, userId);
    }

    public void grantPremium(String token, String userIdOrEmail, String planName, int durationDays, boolean isLifetime) throws EveBackendClient.BackendException {
        revenue.grantPremium(token, userIdOrEmail, planName, durationDays, isLifetime);
    }

    public void grantPremium(String token, String userIdOrEmail, String planName, int durationDays, boolean isLifetime, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        revenue.grantPremium(token, userIdOrEmail, planName, durationDays, isLifetime, notify, notifyTitle, notifyMessage);
    }

    public void extendPremium(String token, String userId, int additionalDays) throws EveBackendClient.BackendException {
        revenue.extendPremium(token, userId, additionalDays);
    }

    public void extendPremium(String token, String userId, int additionalDays, String requestId, String reason) throws EveBackendClient.BackendException {
        revenue.extendPremium(token, userId, additionalDays, requestId, reason);
    }

    public void extendPremium(String token, String userId, int additionalDays, String requestId, String reason, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        revenue.extendPremium(token, userId, additionalDays, requestId, reason, notify, notifyTitle, notifyMessage);
    }

    public void revokePremium(String token, String userId) throws EveBackendClient.BackendException {
        revenue.revokePremium(token, userId);
    }

    public void revokePremium(String token, String userId, String reason) throws EveBackendClient.BackendException {
        revenue.revokePremium(token, userId, reason);
    }

    public void revokePremium(String token, String userId, String reason, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        revenue.revokePremium(token, userId, reason, notify, notifyTitle, notifyMessage);
    }

    public void resetDemoPlan(String token) throws EveBackendClient.BackendException {
        revenue.resetDemoPlan(token);
    }

    public int clearTestOrders(String token) throws EveBackendClient.BackendException {
        return revenue.clearTestOrders(token);
    }

    public int clearTestOrdersDryRun(String token) throws EveBackendClient.BackendException {
        return revenue.clearTestOrdersDryRun(token);
    }

    public EveAdminModels.PremiumConfigModel fetchPremiumConfig(String token) throws EveBackendClient.BackendException {
        return revenue.fetchPremiumConfig(token);
    }

    public void updatePremiumConfig(String token, EveAdminModels.PremiumConfigModel config) throws EveBackendClient.BackendException {
        revenue.updatePremiumConfig(token, config);
    }

    public List<EveAdminModels.PaymentTransactionItem> fetchTransactions(String token, int limit) throws EveBackendClient.BackendException {
        return revenue.fetchTransactions(token, limit, "");
    }

    public List<EveAdminModels.PaymentTransactionItem> fetchTransactions(String token, int limit, String statusFilter) throws EveBackendClient.BackendException {
        return revenue.fetchTransactions(token, limit, statusFilter);
    }

    public EveAdminModels.TransactionsResult fetchTransactionsWithReconciliation(String token, int limit, String statusFilter) throws EveBackendClient.BackendException {
        return revenue.fetchTransactionsWithReconciliation(token, limit, statusFilter);
    }

    public List<EveAdminModels.AdminMemberItem> fetchAdmins(String token) throws EveBackendClient.BackendException {
        return students.fetchAdmins(token);
    }

    public void addAdmin(String token, String email, List<String> rights, String customTitle) throws EveBackendClient.BackendException {
        students.addAdmin(token, email, rights, customTitle);
    }

    public void addAdmin(String token, String email, List<String> rights, String customTitle, boolean isOwner, long expiresAtMs, String presetId) throws EveBackendClient.BackendException {
        students.addAdmin(token, email, rights, customTitle, isOwner, expiresAtMs, presetId);
    }

    public void updateAdminRights(String token, String email, List<String> rights, String customTitle) throws EveBackendClient.BackendException {
        students.updateAdminRights(token, email, rights, customTitle);
    }

    public void updateAdminRights(String token, String email, List<String> rights, String customTitle, Boolean isOwner, Long expiresAtMs, String presetId) throws EveBackendClient.BackendException {
        students.updateAdminRights(token, email, rights, customTitle, isOwner, expiresAtMs, presetId);
    }

    public void setAdminSuspended(String token, String email, boolean suspended, String reason) throws EveBackendClient.BackendException {
        students.setAdminSuspended(token, email, suspended, reason);
    }

    public void removeAdmin(String token, String email) throws EveBackendClient.BackendException {
        students.removeAdmin(token, email);
    }

    public List<EveAdminModels.AuditLogEntry> getCachedAuditLogs() {
        return system.getCachedAuditLogs();
    }

    public List<EveAdminModels.AuditLogEntry> fetchAuditLogs(String token, int limit) throws EveBackendClient.BackendException {
        return system.fetchAuditLogs(token, limit);
    }

    public List<EveAdminModels.AuditLogEntry> fetchAuditLogs(String token, int limit, String targetUserId) throws EveBackendClient.BackendException {
        return system.fetchAuditLogs(token, limit, targetUserId);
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
        return system.fetchAuditLogsPage(token, limit, cursor, category, adminEmail, type, range, q, targetUserId);
    }

    public EveAdminModels.CsvExportBundle exportAuditLogsCsv(
            String token,
            @Nullable String category,
            @Nullable String adminEmail,
            @Nullable String type,
            @Nullable String range,
            @Nullable String q,
            @Nullable String targetUserId) throws EveBackendClient.BackendException {
        return system.exportAuditLogsCsv(token, category, adminEmail, type, range, q, targetUserId);
    }

    public int deleteAuditLogs(String token, String category) throws EveBackendClient.BackendException {
        return system.deleteAuditLogs(token, category);
    }

    public EveAdminModels.AdminProfile fetchAdminMe(String token) throws EveBackendClient.BackendException {
        return students.fetchAdminMe(token);
    }

    public EveAdminModels.AdminStudentItem fetchStudentById(String token, String userId, String fallbackName) throws EveBackendClient.BackendException {
        return students.fetchStudentById(token, userId, fallbackName);
    }

    public JSONObject fetchExamDeletionInfo(String token, String examId) throws EveBackendClient.BackendException {
        return exams.fetchExamDeletionInfo(token, examId);
    }

    public void deleteExam(String token, String examId) throws EveBackendClient.BackendException {
        exams.deleteExam(token, examId);
    }

    public JSONObject createExamFullPayload(String token, JSONObject payload) throws EveBackendClient.BackendException {
        return exams.createExamFullPayload(token, payload);
    }

    public void updateExamFullPayload(String token, String examId, JSONObject payload) throws EveBackendClient.BackendException {
        exams.updateExamFullPayload(token, examId, payload);
    }

    public List<EveAdminModels.ExamPresetItem> getCachedExamPresets() {
        return exams.getCachedExamPresets();
    }

    public List<EveAdminModels.ExamPresetItem> fetchExamPresets(
            String token,
            @Nullable String region,
            @Nullable String query) throws EveBackendClient.BackendException {
        return exams.fetchExamPresets(token, region, query);
    }

    public EveAdminModels.ExamPresetItem saveExamPreset(
            String token,
            @Nullable String presetId,
            JSONObject payload) throws EveBackendClient.BackendException {
        return exams.saveExamPreset(token, presetId, payload);
    }

    public JSONObject archiveExam(String token, String examId) throws EveBackendClient.BackendException {
        return exams.archiveExam(token, examId);
    }

    public JSONObject softDeleteExam(String token, String examId) throws EveBackendClient.BackendException {
        return exams.softDeleteExam(token, examId);
    }

    public JSONObject restoreExam(String token, String examId, @Nullable String publishMode) throws EveBackendClient.BackendException {
        return exams.restoreExam(token, examId, publishMode);
    }

    public JSONObject uploadExamAvatarImage(String token, String examId, byte[] imageBytes, String mimeType) throws EveBackendClient.BackendException {
        return exams.uploadExamAvatarImage(token, examId, imageBytes, mimeType, null);
    }

    public JSONObject uploadExamAvatarImage(String token, String examId, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return exams.uploadExamAvatarImage(token, examId, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public JSONObject bulkCopyExamAvatarToTests(String token, String examId) throws EveBackendClient.BackendException {
        return exams.bulkCopyExamAvatarToTests(token, examId);
    }

    public JSONObject bulkUploadExamTestsAvatarImage(String token, String examId, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return exams.bulkUploadExamTestsAvatarImage(token, examId, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public JSONObject bulkSetExamTestsAvatarPlayback(String token, String examId, String playbackMode) throws EveBackendClient.BackendException {
        return exams.bulkSetExamTestsAvatarPlayback(token, examId, playbackMode);
    }

    public JSONObject bulkSetExamTestsAvatarEmoji(String token, String examId, String emoji, Integer colorIndex, boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return exams.bulkSetExamTestsAvatarEmoji(token, examId, emoji, colorIndex, preserveAvatarUrl);
    }

    public JSONObject setExamAvatarEmoji(String token, String examId, String emoji, Integer colorIndex) throws EveBackendClient.BackendException {
        return exams.setExamAvatarEmoji(token, examId, emoji, colorIndex, false);
    }

    public JSONObject setExamAvatarEmoji(String token, String examId, String emoji, Integer colorIndex, boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return exams.setExamAvatarEmoji(token, examId, emoji, colorIndex, preserveAvatarUrl);
    }

    public JSONObject setGeneratedTestAvatarEmoji(String token, String testId, String emoji, Integer colorIndex, boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return exams.setGeneratedTestAvatarEmoji(token, testId, emoji, colorIndex, preserveAvatarUrl);
    }

    public JSONObject deleteExamAvatar(String token, String examId) throws EveBackendClient.BackendException {
        return exams.deleteExamAvatar(token, examId);
    }

    public JSONObject uploadExamSyllabusPdf(String token, String examId, String fileName, byte[] pdfBytes) throws EveBackendClient.BackendException {
        return exams.uploadExamSyllabusPdf(token, examId, fileName, pdfBytes);
    }

    public void removeSyllabus(String token, String examId) throws EveBackendClient.BackendException {
        exams.removeSyllabus(token, examId);
    }

    public void reassignSyllabus(String token, String sourceExamId, String targetExamId) throws EveBackendClient.BackendException {
        exams.reassignSyllabus(token, sourceExamId, targetExamId, "", "");
    }

    public void reassignSyllabus(String token, String sourceExamId, String targetExamId, String expectedSyllabusUrl, String expectedSyllabusFileName) throws EveBackendClient.BackendException {
        exams.reassignSyllabus(token, sourceExamId, targetExamId, expectedSyllabusUrl, expectedSyllabusFileName);
    }

    public int shareSyllabusToSubExams(String token, String parentExamId) throws EveBackendClient.BackendException {
        return exams.shareSyllabusToSubExams(token, parentExamId);
    }

    public List<EveAdminModels.PremiumUserItem> fetchPremiumUsers(String token) throws EveBackendClient.BackendException {
        return revenue.fetchPremiumUsers(token);
    }

    public List<EveAdminModels.BannerItem> getCachedBanners() {
        return content.getCachedBanners();
    }

    public List<EveAdminModels.BannerItem> fetchBanners(String token) throws EveBackendClient.BackendException {
        return content.fetchBanners(token);
    }

    public EveAdminModels.BannersManageResult fetchBannersManageResult(String token) throws EveBackendClient.BackendException {
        return content.fetchBannersManageResult(token);
    }

    public List<EveAdminModels.BannerItem> fetchPreviewBanners(
            String token, @Nullable String placement, @Nullable String examId) throws EveBackendClient.BackendException {
        return content.fetchPreviewBanners(token, placement, examId);
    }

    public EveAdminModels.BannerItem createBanner(
            String token,
            org.json.JSONObject metadata,
            @Nullable byte[] mediaBytes,
            @Nullable String fileName,
            @Nullable String mediaMime,
            @Nullable byte[] posterBytes,
            @Nullable String posterMime) throws EveBackendClient.BackendException {
        return content.createBanner(token, metadata, mediaBytes, fileName, mediaMime, posterBytes, posterMime);
    }

    public EveAdminModels.BannerItem updateBanner(
            String token,
            String bannerId,
            org.json.JSONObject metadata,
            @Nullable byte[] mediaBytes,
            @Nullable String fileName,
            @Nullable String mediaMime,
            @Nullable byte[] posterBytes,
            @Nullable String posterMime) throws EveBackendClient.BackendException {
        return content.updateBanner(token, bannerId, metadata, mediaBytes, fileName, mediaMime, posterBytes, posterMime);
    }

    public EveAdminModels.BannerItem uploadBannerMedia(String token, byte[] mediaBytes, String mimeType, String linkUrl, String linkLabel) throws EveBackendClient.BackendException {
        return content.uploadBannerMedia(token, mediaBytes, mimeType, linkUrl, linkLabel);
    }

    public EveAdminModels.BannerItem uploadBannerMedia(String token, byte[] mediaBytes, String mimeType, String linkUrl, String linkLabel, boolean active) throws EveBackendClient.BackendException {
        return content.uploadBannerMedia(token, mediaBytes, mimeType, linkUrl, linkLabel, active);
    }

    public void reorderBanners(String token, List<String> orderedIds) throws EveBackendClient.BackendException {
        content.reorderBanners(token, orderedIds);
    }

    public void reorderBanners(String token, List<String> orderedIds, @Nullable String placement, @Nullable String targetExamId) throws EveBackendClient.BackendException {
        content.reorderBanners(token, orderedIds, placement, targetExamId);
    }

    public void setBannerActive(String token, String bannerId, boolean active) throws EveBackendClient.BackendException {
        content.setBannerActive(token, bannerId, active);
    }

    public void setBannerStatus(String token, String bannerId, String status) throws EveBackendClient.BackendException {
        content.setBannerStatus(token, bannerId, status);
    }

    public int resetBannerCap(String token, String bannerId) throws EveBackendClient.BackendException {
        return content.resetBannerCap(token, bannerId);
    }

    public EveAdminModels.BannerItem restoreBanner(String token, String bannerId) throws EveBackendClient.BackendException {
        return content.restoreBanner(token, bannerId);
    }

    public EveAdminModels.BannerKillSwitches updateBannerKillSwitches(
            String token, @Nullable Boolean bannersDisabled, @Nullable Boolean popupsDisabled) throws EveBackendClient.BackendException {
        return content.updateBannerKillSwitches(token, bannersDisabled, popupsDisabled);
    }

    public void updateBannerLink(String token, String bannerId, String linkUrl, String linkLabel) throws EveBackendClient.BackendException {
        content.updateBannerLink(token, bannerId, linkUrl, linkLabel);
    }

    public void deleteBanner(String token, String bannerId) throws EveBackendClient.BackendException {
        content.deleteBanner(token, bannerId);
    }

    public boolean hasCachedPollsSnapshot() {
        return content.hasCachedPollsSnapshot();
    }

    public List<EveAdminModels.PollItem> getCachedPolls() {
        return content.getCachedPolls();
    }

    public List<EveAdminModels.PollItem> fetchPolls(String token) throws EveBackendClient.BackendException {
        return content.fetchPolls(token);
    }

    public void createPoll(String token, String question, List<String> options) throws EveBackendClient.BackendException {
        content.createPoll(token, question, options, true, true, -1, "");
    }

    public void createPoll(String token, String question, List<String> options, boolean active) throws EveBackendClient.BackendException {
        content.createPoll(token, question, options, active, true, -1, "");
    }

    public void createPoll(String token, String question, List<String> options, boolean active, boolean isQuiz, int correctOptionIndex, String explanation) throws EveBackendClient.BackendException {
        content.createPoll(token, question, options, active, isQuiz, correctOptionIndex, explanation);
    }

    public void createPoll(String token, String question, List<String> options, boolean active, boolean isQuiz, int correctOptionIndex, String explanation, @Nullable String targetCategory, @Nullable String targetExamId, boolean isSilent) throws EveBackendClient.BackendException {
        content.createPoll(token, question, options, active, isQuiz, correctOptionIndex, explanation, targetCategory, targetExamId, isSilent);
    }

    public void setPollActive(String token, String pollId, boolean active) throws EveBackendClient.BackendException {
        content.setPollActive(token, pollId, active);
    }

    public void deletePoll(String token, String pollId) throws EveBackendClient.BackendException {
        content.deletePoll(token, pollId);
    }

    public boolean hasCachedBroadcastsSnapshot() {
        return content.hasCachedBroadcastsSnapshot();
    }

    public List<EveAdminModels.BroadcastItem> getCachedBroadcasts() {
        return content.getCachedBroadcasts();
    }

    public List<EveAdminModels.BroadcastItem> fetchBroadcasts(String token) throws EveBackendClient.BackendException {
        return content.fetchBroadcasts(token);
    }

    public void sendBroadcast(String token, String title, String message) throws EveBackendClient.BackendException {
        content.sendBroadcast(token, title, message, "", "", 0, "");
    }

    public void sendBroadcast(String token, String title, String message, String stickerDocId, String stickerAccessHash, int stickerDcId, String stickerEmoji) throws EveBackendClient.BackendException {
        content.sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji);
    }

    public void deleteBroadcast(String token, String id) throws EveBackendClient.BackendException {
        content.deleteBroadcast(token, id);
    }

    public void editBroadcast(String token, String id, String title, String message) throws EveBackendClient.BackendException {
        content.editBroadcast(token, id, title, message);
    }

    public void pinBroadcast(String token, String id, boolean pinned) throws EveBackendClient.BackendException {
        content.pinBroadcast(token, id, pinned);
    }

    public void pinBroadcast(String token, String id, boolean pinned, long pinnedUntilMs) throws EveBackendClient.BackendException {
        content.pinBroadcast(token, id, pinned, pinnedUntilMs);
    }

    public List<EveAdminModels.QuestionReportItem> getCachedReports(String type) {
        return content.getCachedReports(type);
    }

    public List<EveAdminModels.QuestionReportItem> fetchReports(String token, String type) throws EveBackendClient.BackendException {
        return content.fetchReports(token, type);
    }

    public EveAdminModels.AdminQuestionItem fetchQuestionById(String token, String questionId) throws EveBackendClient.BackendException {
        return content.fetchQuestionById(token, questionId);
    }

    public void fixFlaggedQuestion(
            String token, String reportId, String questionText, String optionA, String optionB,
            String optionC, String optionD, String correctAnswer, String explanation, String topic) throws EveBackendClient.BackendException {
        content.fixFlaggedQuestion(token, reportId, questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic);
    }

    public void deleteFlaggedQuestion(String token, String reportId) throws EveBackendClient.BackendException {
        content.deleteFlaggedQuestion(token, reportId);
    }

    public EveAdminModels.ReportGroupPage fetchReportedGroups(
            String token, String status, String type, int limit, @Nullable String cursor)
            throws EveBackendClient.BackendException {
        return content.fetchReportedGroups(token, status, type, limit, cursor);
    }

    public void dismissReport(String token, String id) throws EveBackendClient.BackendException {
        content.dismissReport(token, id);
    }

    public void dismissReportWithReason(String token, String id, String dismissReason, String resolutionNote)
            throws EveBackendClient.BackendException {
        content.dismissReportWithReason(token, id, dismissReason, resolutionNote);
    }

    public void deleteReport(String token, String id) throws EveBackendClient.BackendException {
        content.deleteReport(token, id);
    }

    public EveAdminModels.AppConfigModel updateAnnouncementChannelName(String token, String channelName) throws EveBackendClient.BackendException {
        return content.updateAnnouncementChannelName(token, channelName);
    }

    public EveAdminModels.AppConfigModel uploadAnnouncementChannelAvatar(String token, byte[] imageBytes, String mimeType) throws EveBackendClient.BackendException {
        return content.uploadAnnouncementChannelAvatar(token, imageBytes, mimeType, null);
    }

    public EveAdminModels.AppConfigModel uploadAnnouncementChannelAvatar(String token, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return content.uploadAnnouncementChannelAvatar(token, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public EveAdminModels.AppConfigModel updateAnnouncementChannelAvatarEmoji(String token, String avatarEmojiDescriptor, boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return content.updateAnnouncementChannelAvatarEmoji(token, avatarEmojiDescriptor, preserveAvatarUrl);
    }

    public EveAdminModels.AppConfigModel deleteAnnouncementChannelAvatar(String token) throws EveBackendClient.BackendException {
        return content.deleteAnnouncementChannelAvatar(token);
    }

    public EveAdminModels.AppConfigModel uploadMaintenanceAvatar(String token, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return content.uploadMaintenanceAvatar(token, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public EveAdminModels.AppConfigModel updateMaintenanceAvatarEmoji(String token, String avatarEmojiDescriptor, boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return content.updateMaintenanceAvatarEmoji(token, avatarEmojiDescriptor, preserveAvatarUrl);
    }

    public EveAdminModels.AppConfigModel deleteMaintenanceAvatar(String token) throws EveBackendClient.BackendException {
        return content.deleteMaintenanceAvatar(token);
    }

    public List<EveAdminModels.FeedbackMessageItem> fetchFeedbackMessages(String token) throws EveBackendClient.BackendException {
        return content.fetchFeedbackMessages(token);
    }

    public void replyFeedbackMessage(String token, String id, String reply) throws EveBackendClient.BackendException {
        content.replyFeedbackMessage(token, id, reply);
    }

    public void markFeedbackRead(String token, String id) throws EveBackendClient.BackendException {
        content.markFeedbackRead(token, id);
    }

    public void deleteFeedbackMessage(String token, String id) throws EveBackendClient.BackendException {
        content.deleteFeedbackMessage(token, id);
    }

    public List<EveAdminModels.FeedbackPostItem> fetchFeedbackPosts(String token) throws EveBackendClient.BackendException {
        return content.fetchFeedbackPosts(token);
    }

    public void createFeedbackPost(String token, String title, String message) throws EveBackendClient.BackendException {
        content.createFeedbackPost(token, title, message);
    }

    public void deleteFeedbackPost(String token, String id) throws EveBackendClient.BackendException {
        content.deleteFeedbackPost(token, id);
    }

    public JSONObject fetchAppContent(String token, String type) throws EveBackendClient.BackendException {
        return content.fetchAppContent(token, type);
    }

    public void updateAppContent(String token, String type, String title, String body) throws EveBackendClient.BackendException {
        content.updateAppContent(token, type, title, body);
    }

    public EveAdminModels.AppConfigModel getCachedAppConfig() {
        return system.getCachedAppConfig();
    }

    public EveAdminModels.AppConfigModel fetchAppConfig(String token) throws EveBackendClient.BackendException {
        return system.fetchAppConfig(token);
    }

    public EveAdminModels.AppConfigModel updateAppConfig(
            String token, int minVersionCode, boolean maintenanceMode, String maintenanceMessage, String defaultPublishMode) throws EveBackendClient.BackendException {
        return system.updateAppConfig(token, minVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode, null, null, null, null);
    }

    public EveAdminModels.AppConfigModel updateAppConfig(
            String token, int minVersionCode, boolean maintenanceMode, String maintenanceMessage, String defaultPublishMode,
            String officialTelegramChannelUsername, String officialTelegramSupportUsername) throws EveBackendClient.BackendException {
        return system.updateAppConfig(token, minVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode,
                officialTelegramChannelUsername, officialTelegramSupportUsername, null, null);
    }

    public EveAdminModels.AppConfigModel updateAppConfig(
            String token, int minVersionCode, boolean maintenanceMode, String maintenanceMessage, String defaultPublishMode,
            String officialTelegramChannelUsername, String officialTelegramSupportUsername, String aiProvider, String aiModel) throws EveBackendClient.BackendException {
        return system.updateAppConfig(token, minVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode,
                officialTelegramChannelUsername, officialTelegramSupportUsername, aiProvider, aiModel);
    }

    public EveAdminModels.AppConfigModel updateAppConfigPatch(String token, JSONObject patch) throws EveBackendClient.BackendException {
        return system.updateAppConfigPatch(token, patch);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveGlobalLeaderboardTheme(
            String token,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean applyToAllExams) throws EveBackendClient.BackendException {
        return system.saveGlobalLeaderboardTheme(token, theme, applyToAllExams);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveGlobalLeaderboardTheme(
            String token,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean applyToAllExams,
            @androidx.annotation.Nullable List<String> selectedExamIds,
            boolean updateGlobal) throws EveBackendClient.BackendException {
        return system.saveGlobalLeaderboardTheme(token, theme, applyToAllExams, selectedExamIds, updateGlobal);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveGlobalLeaderboardTheme(
            String token,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean applyToAllExams,
            @androidx.annotation.Nullable List<String> selectedExamIds,
            boolean updateGlobal,
            @androidx.annotation.Nullable Boolean showRankDelta) throws EveBackendClient.BackendException {
        return system.saveGlobalLeaderboardTheme(token, theme, applyToAllExams, selectedExamIds, updateGlobal, showRankDelta);
    }

    public List<EveAdminModels.ExamAnalyticsItem> getCachedExamAnalytics() {
        return system.getCachedExamAnalytics();
    }

    public List<EveAdminModels.ExamAnalyticsItem> fetchExamAnalytics(String token) throws EveBackendClient.BackendException {
        return system.fetchExamAnalytics(token, 0);
    }

    public List<EveAdminModels.ExamAnalyticsItem> fetchExamAnalytics(String token, int days) throws EveBackendClient.BackendException {
        return system.fetchExamAnalytics(token, days);
    }

    public EveAdminModels.ScopedExamAnalyticsBundle fetchExamAnalyticsScoped(String token, @Nullable String examId, boolean includeChildren, int days) throws EveBackendClient.BackendException {
        return system.fetchExamAnalyticsScoped(token, examId, includeChildren, days);
    }

    public List<EveAdminModels.QuestionAnalyticsItem> fetchQuestionAnalytics(String token, String examId) throws EveBackendClient.BackendException {
        return system.fetchQuestionAnalytics(token, examId);
    }

    public List<EveAdminModels.QuestionAnalyticsItem> fetchQuestionAnalytics(String token, @Nullable String examId, boolean includeChildren, int days) throws EveBackendClient.BackendException {
        return system.fetchQuestionAnalytics(token, examId, includeChildren, days);
    }

    public List<EveAdminModels.WeakTopicItem> fetchWeakTopics(String token, String examId) throws EveBackendClient.BackendException {
        return system.fetchWeakTopics(token, examId);
    }

    public List<EveAdminModels.WeakTopicItem> fetchWeakTopics(String token, @Nullable String examId, boolean includeChildren, int days) throws EveBackendClient.BackendException {
        return system.fetchWeakTopics(token, examId, includeChildren, days);
    }

    public EveAdminModels.FunnelAnalyticsData fetchFunnelAnalytics(String token) throws EveBackendClient.BackendException {
        return system.fetchFunnelAnalytics(token);
    }

    public List<EveAdminModels.QuestionQualityItem> fetchQuestionQuality(String token, String examId, int limit) throws EveBackendClient.BackendException {
        return system.fetchQuestionQuality(token, examId, limit);
    }

    public List<EveAdminModels.QuestionQualityItem> fetchQuestionQuality(String token, @Nullable String examId, boolean includeChildren, int days, int limit) throws EveBackendClient.BackendException {
        return system.fetchQuestionQuality(token, examId, includeChildren, days, limit);
    }

    public EveAdminModels.ContentGapsData fetchContentGaps(String token) throws EveBackendClient.BackendException {
        return system.fetchContentGaps(token);
    }

    public EveAdminModels.RevenueAnalyticsData fetchRevenueAnalytics(String token) throws EveBackendClient.BackendException {
        return system.fetchRevenueAnalytics(token);
    }

    public List<EveAdminModels.CrashSignatureItem> fetchCrashSignatures(String token) throws EveBackendClient.BackendException {
        return system.fetchCrashSignatures(token, "open");
    }

    public List<EveAdminModels.CrashSignatureItem> fetchCrashSignatures(String token, String status) throws EveBackendClient.BackendException {
        return system.fetchCrashSignatures(token, status);
    }

    public EveAdminModels.CrashDetailBundle fetchCrashDetail(String token, String signature) throws EveBackendClient.BackendException {
        return system.fetchCrashDetail(token, signature);
    }

    public void resolveCrashSignature(String token, String signature) throws EveBackendClient.BackendException {
        system.resolveCrashSignature(token, signature);
    }

    public void deleteCrashSignature(String token, String signature) throws EveBackendClient.BackendException {
        system.deleteCrashSignature(token, signature);
    }

    public EveAdminModels.SecurityEventsBundle fetchSecurityEvents(String token) throws EveBackendClient.BackendException {
        return system.fetchSecurityEvents(token);
    }

    public JSONObject exportExams(String token) throws EveBackendClient.BackendException {
        return system.exportExams(token);
    }

    public List<EveAdminModels.SystemServiceStatus> fetchSystemHealth(String token) throws EveBackendClient.BackendException {
        return system.fetchSystemHealth(token);
    }

    public EveAdminModels.SystemHealthBundle fetchSystemHealthBundle(String token) throws EveBackendClient.BackendException {
        return system.fetchSystemHealthBundle(token, false);
    }

    public EveAdminModels.SystemHealthBundle fetchSystemHealthBundle(String token, boolean forceRefresh) throws EveBackendClient.BackendException {
        return system.fetchSystemHealthBundle(token, forceRefresh);
    }

    public List<EveAdminModels.OperationTimelineEntry> fetchOperationsTimeline(String token, int limit, String category) throws EveBackendClient.BackendException {
        return system.fetchOperationsTimeline(token, limit, category);
    }

    public List<EveAdminModels.GenerationJobItem> fetchFailedJobs(String token) throws EveBackendClient.BackendException {
        return system.fetchFailedJobs(token);
    }

    public EveAdminModels.GlobalSearchResult globalAdminSearch(String token, String query) throws EveBackendClient.BackendException {
        return system.globalAdminSearch(token, query);
    }

    public EveAdminModels.IncidentsBoardData fetchIncidentsBoard(String token) throws EveBackendClient.BackendException {
        return system.fetchIncidentsBoard(token);
    }

    public EveAdminModels.CsvExportBundle exportCsv(String token, String type) throws EveBackendClient.BackendException {
        return system.exportCsv(token, type);
    }

    public int bulkDeleteQuestions(String token, List<String> ids) throws EveBackendClient.BackendException {
        return exams.bulkDeleteQuestions(token, ids);
    }

    public int bulkUpdateQuestionTopic(String token, List<String> ids, String topic) throws EveBackendClient.BackendException {
        return exams.bulkUpdateQuestionTopic(token, ids, topic);
    }

    public String createQuestionFull(
            String token, String examId, String questionText, String optionA, String optionB,
            String optionC, String optionD, String correctAnswer, String explanation, String topic,
            boolean isPyq, int pyqYear, String pyqPaper,
            String questionTextHi, String optionAHi, String optionBHi, String optionCHi, String optionDHi, String explanationHi) throws EveBackendClient.BackendException {
        return exams.createQuestionFull(token, examId, questionText, optionA, optionB, optionC, optionD,
                correctAnswer, explanation, topic, isPyq, pyqYear, pyqPaper,
                questionTextHi, optionAHi, optionBHi, optionCHi, optionDHi, explanationHi);
    }

    public void updateQuestionFull(
            String token, String questionId, String examId, String questionText, String optionA,
            String optionB, String optionC, String optionD, String correctAnswer, String explanation, String topic,
            boolean isPyq, int pyqYear, String pyqPaper,
            String questionTextHi, String optionAHi, String optionBHi, String optionCHi, String optionDHi, String explanationHi) throws EveBackendClient.BackendException {
        exams.updateQuestionFull(token, questionId, examId, questionText, optionA, optionB, optionC, optionD,
                correctAnswer, explanation, topic, isPyq, pyqYear, pyqPaper,
                questionTextHi, optionAHi, optionBHi, optionCHi, optionDHi, explanationHi);
    }

    public void reorderExams(String token, List<String> orderedIds) throws EveBackendClient.BackendException {
        exams.reorderExams(token, orderedIds);
    }

    public List<EveAdminModels.FailedGenerationItem> fetchFailedGenerations(String token) throws EveBackendClient.BackendException {
        return exams.fetchFailedGenerations(token);
    }

    public int bulkUpdateGeneratedTestsStatus(String token, List<String> ids, String status) throws EveBackendClient.BackendException {
        return exams.bulkUpdateGeneratedTestsStatus(token, ids, status);
    }

    public int approveAllCleanGeneratedTests(String token, @Nullable String scopedExamId, @Nullable List<String> candidateIds) throws EveBackendClient.BackendException {
        return exams.approveAllCleanGeneratedTests(token, scopedExamId, candidateIds);
    }

    public int bulkSetStudentsDisabled(String token, List<String> userIds, boolean disabled) throws EveBackendClient.BackendException {
        return students.bulkSetStudentsDisabled(token, userIds, disabled);
    }

    public JSONObject resetStudentAttemptLock(String token, String userId, String examId) throws EveBackendClient.BackendException {
        return students.resetStudentAttemptLock(token, userId, examId);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            long scheduledAtMs) throws EveBackendClient.BackendException {
        content.sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, scheduledAtMs, false);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            long scheduledAtMs,
            boolean dispatchedToTelegram) throws EveBackendClient.BackendException {
        content.sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, scheduledAtMs, dispatchedToTelegram);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            @Nullable String stickerSetId,
            @Nullable String stickerSetAccessHash,
            @Nullable String stickerMimeType,
            long scheduledAtMs,
            boolean dispatchedToTelegram) throws EveBackendClient.BackendException {
        content.sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, stickerSetId, stickerSetAccessHash, stickerMimeType, scheduledAtMs, dispatchedToTelegram, null, null);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            @Nullable String stickerSetId,
            @Nullable String stickerSetAccessHash,
            @Nullable String stickerMimeType,
            long scheduledAtMs,
            boolean dispatchedToTelegram,
            @Nullable byte[] imageBytes,
            @Nullable String imageMime,
            @Nullable String targetCategory,
            @Nullable String targetExamId,
            boolean isSilent,
            boolean pinned,
            long pinnedUntilMs) throws EveBackendClient.BackendException {
        content.sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji,
                stickerSetId, stickerSetAccessHash, stickerMimeType, scheduledAtMs, dispatchedToTelegram,
                imageBytes, imageMime, targetCategory, targetExamId, isSilent, pinned, pinnedUntilMs);
    }

    public void updateScheduledBroadcast(
            String token,
            String id,
            String title,
            String message,
            long scheduledAtMs) throws EveBackendClient.BackendException {
        content.updateScheduledBroadcast(token, id, title, message, scheduledAtMs);
    }

    public void cancelScheduledBroadcast(String token, String id) throws EveBackendClient.BackendException {
        content.cancelScheduledBroadcast(token, id);
    }

    public int bulkDeleteBroadcasts(String token, List<String> ids) throws EveBackendClient.BackendException {
        return content.bulkDeleteBroadcasts(token, ids);
    }

    public void bulkDismissReports(String token, List<String> ids) throws EveBackendClient.BackendException {
        content.bulkDismissReports(token, ids);
    }

    public int bulkDeleteReports(String token, List<String> ids) throws EveBackendClient.BackendException {
        return content.bulkDeleteReports(token, ids);
    }

    public List<EveAdminModels.ModerationInboxItem> fetchModerationInbox(String token, String status, String kind) throws EveBackendClient.BackendException {
        return content.fetchModerationInbox(token, status, kind);
    }

    public void updateModerationItem(String token, String kind, String id, String status, String reply) throws EveBackendClient.BackendException {
        content.updateModerationItem(token, kind, id, status, reply);
    }

    public void runWithAdminToken(ResultCallback<?> errorTarget, TokenWork work) {
        core.withAdminToken(errorTarget, work);
    }

    public void runDownloadTask(Runnable task) {
        core.runDownloadTask(task);
    }

    public void runDownloadTask(Runnable task, @Nullable Runnable onOverload) {
        core.runDownloadTask(task, onOverload);
    }

    public <T> void postSuccess(ResultCallback<T> callback, T value) {
        core.postSuccess(callback, value);
    }

    public void postError(ResultCallback<?> callback, String message, int httpStatus) {
        core.postError(callback, message, httpStatus);
    }

    public void postError(ResultCallback<?> callback, String message, int httpStatus, String operationContext) {
        core.postError(callback, message, httpStatus, operationContext);
    }
}
