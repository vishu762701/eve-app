package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable data contracts and JSON parsers matching EVE Worker + D1 admin routes.
 */
public final class EveAdminModels {

    private EveAdminModels() {
    }

    public static final String RIGHT_MANAGE_EXAMS = "manage_exams";
    public static final String RIGHT_MANAGE_QUESTIONS = "manage_questions";
    public static final String RIGHT_MANAGE_GENERATED_TESTS = "manage_generated_tests";
    public static final String RIGHT_MANAGE_SYLLABUS = "manage_syllabus";
    public static final String RIGHT_MANAGE_USERS = "manage_users";
    public static final String RIGHT_MANAGE_ADMINS_RIGHTS = "manage_admins_rights";
    public static final String RIGHT_MANAGE_PREMIUM = "manage_premium";
    public static final String RIGHT_SEND_BROADCASTS = "send_broadcasts";
    public static final String RIGHT_MODERATE_FEEDBACK = "moderate_feedback";
    public static final String RIGHT_MANAGE_CONFIG = "manage_config_maintenance";
    public static final String RIGHT_MANAGE_CONTENT = "manage_content";
    public static final String RIGHT_VIEW_ANALYTICS_LOGS = "view_analytics_logs";
    public static final String RIGHT_EXPORT_DATA = "export_data";

    public static final String[] ALL_RIGHTS = new String[] {
            RIGHT_MANAGE_EXAMS,
            RIGHT_MANAGE_QUESTIONS,
            RIGHT_MANAGE_GENERATED_TESTS,
            RIGHT_MANAGE_SYLLABUS,
            RIGHT_MANAGE_USERS,
            RIGHT_MANAGE_ADMINS_RIGHTS,
            RIGHT_MANAGE_PREMIUM,
            RIGHT_SEND_BROADCASTS,
            RIGHT_MODERATE_FEEDBACK,
            RIGHT_MANAGE_CONFIG,
            RIGHT_MANAGE_CONTENT,
            RIGHT_VIEW_ANALYTICS_LOGS,
            RIGHT_EXPORT_DATA
    };

    public static final class AdminProfile {
        public final String email;
        public final boolean isOwner;
        public final String customTitle;
        public final Set<String> rights;

        public AdminProfile(String email, boolean isOwner, String customTitle, Set<String> rights) {
            this.email = email != null ? email : "";
            this.isOwner = isOwner;
            this.customTitle = customTitle != null && !customTitle.trim().isEmpty() ? customTitle.trim() : (isOwner ? "Owner" : "Admin");
            this.rights = rights != null ? Collections.unmodifiableSet(new HashSet<>(rights)) : Collections.emptySet();
        }

        public static AdminProfile fromJson(JSONObject data) {
            return EveAdminUserModels.parseAdminProfile(data);
        }
    }

    public static final class AdminExamItem {
        public final String id;
        public final String examName;
        public final String category;
        public final int timeLimitMinutes;
        public final int questionCount;
        public final String testNumber;
        public final String negativeMarkingText;
        public final String publishMode;
        public final String generationPrompt;
        public final String parentExamId;
        public final String syllabusFileName;
        public final String syllabusUrl;
        public final String imageUrl;
        public final String avatarUrl;
        public final String avatarEmoji;
        public final int avatarColor;
        public final String aiPrompt;
        public final String aiLanguage;
        public final String aiDifficulty;
        public final Map<String, Double> cutoffs;
        public final boolean autoGenerationEnabled;
        public final String autoGenTime;
        public final int autoGenCount;
        public final String lastGeneratedDate;
        public final String lastGenerationStatus;
        public final String lastGenerationError;
        public final long lastGenerationTimeMs;
        public final long syllabusSizeBytes;
        public final long syllabusUploadedAtMs;
        public final int displayOrder;
        public final org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme;
        public final int bankQuestionCount;
        public final int easyEveryNTests;
        public final String syllabusOutline;
        public final int topicCount;
        public final boolean topicAutoGenEnabled;
        public final int topicQuestionsPerTest;
        public final int topicTargetSetsPerTopic;
        public final int topicDailyCount;
        public final int consecutiveGenFailures;
        public final int topicConsecutiveGenFailures;
        public final String lastFullGeneratedDate;
        public final String lastTopicGeneratedDate;
        public final long lastManualGeneratedAtMs;
        public final String officialSyllabusUrl;
        public final String syllabusHash;
        public final long syllabusCheckedAtMs;
        public final int liveTestCount;
        public final int totalTestCount;
        public final int subExamCount;
        public final String accessRule;
        public final int freeMockLimit;
        public final String targetExamDate;
        public final boolean enableFullTests;
        public final boolean enableTopicTests;
        public final boolean enablePyqTests;
        public final boolean enableLeaderboard;
        public final String cutoffMode;
        public final int officialCutoffYear;
        public final Map<String, Double> officialCutoffs;
        public final int autoCutoffMinSample;
        public final long deletedAtMs;
        public final MarkingRules markingRules;
        public final List<ExamSectionItem> sections;
        public final String customPromptNotes;
        public final String difficultyMode;

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, "", "", "", "", "", "", -1,
                    generationPrompt, "bilingual", "mixed", null, false, "00:00", "", "idle", "", 0L);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, imageUrl, "", -1,
                    generationPrompt, "bilingual", "mixed", null, false, "00:00", "", "idle", "", 0L);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    generationPrompt, "bilingual", "mixed", null, false, "00:00", "", "idle", "", 0L);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, null, false, "00:00", "", "idle", "", 0L);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    0L, 0L, 0, 1);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, 1);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount,
                    org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount,
                    leaderboardTheme, -1);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                int bankQuestionCount) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount,
                    leaderboardTheme, bankQuestionCount, 0, "");
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                int bankQuestionCount,
                int easyEveryNTests,
                String syllabusOutline) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount,
                    leaderboardTheme, bankQuestionCount, easyEveryNTests, syllabusOutline,
                    -1, false, 20, 3, 1, 0, 0, "", "", 0L);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                int bankQuestionCount,
                int easyEveryNTests,
                String syllabusOutline,
                int topicCount,
                boolean topicAutoGenEnabled,
                int topicQuestionsPerTest,
                int topicTargetSetsPerTopic,
                int topicDailyCount,
                int consecutiveGenFailures,
                int topicConsecutiveGenFailures,
                String lastFullGeneratedDate,
                String lastTopicGeneratedDate,
                long lastManualGeneratedAtMs) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount,
                    leaderboardTheme, bankQuestionCount, easyEveryNTests, syllabusOutline,
                    topicCount, topicAutoGenEnabled, topicQuestionsPerTest, topicTargetSetsPerTopic,
                    topicDailyCount, consecutiveGenFailures, topicConsecutiveGenFailures,
                    lastFullGeneratedDate, lastTopicGeneratedDate, lastManualGeneratedAtMs,
                    "", "", 0L);
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                int bankQuestionCount,
                int easyEveryNTests,
                String syllabusOutline,
                int topicCount,
                boolean topicAutoGenEnabled,
                int topicQuestionsPerTest,
                int topicTargetSetsPerTopic,
                int topicDailyCount,
                int consecutiveGenFailures,
                int topicConsecutiveGenFailures,
                String lastFullGeneratedDate,
                String lastTopicGeneratedDate,
                long lastManualGeneratedAtMs,
                String officialSyllabusUrl,
                String syllabusHash,
                long syllabusCheckedAtMs) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount, leaderboardTheme,
                    bankQuestionCount, easyEveryNTests, syllabusOutline, topicCount, topicAutoGenEnabled,
                    topicQuestionsPerTest, topicTargetSetsPerTopic, topicDailyCount,
                    consecutiveGenFailures, topicConsecutiveGenFailures,
                    lastFullGeneratedDate, lastTopicGeneratedDate, lastManualGeneratedAtMs,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs,
                    -1, -1, -1, "free", 0, "", true, true, true, true,
                    cutoffs != null && !cutoffs.isEmpty() ? "manual" : "off", 0, null, 30, 0L,
                    null, null, "");
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                int bankQuestionCount,
                int easyEveryNTests,
                String syllabusOutline,
                int topicCount,
                boolean topicAutoGenEnabled,
                int topicQuestionsPerTest,
                int topicTargetSetsPerTopic,
                int topicDailyCount,
                int consecutiveGenFailures,
                int topicConsecutiveGenFailures,
                String lastFullGeneratedDate,
                String lastTopicGeneratedDate,
                long lastManualGeneratedAtMs,
                String officialSyllabusUrl,
                String syllabusHash,
                long syllabusCheckedAtMs,
                int liveTestCount,
                int totalTestCount,
                int subExamCount,
                String accessRule,
                int freeMockLimit,
                String targetExamDate,
                boolean enableFullTests,
                boolean enableTopicTests,
                boolean enablePyqTests,
                boolean enableLeaderboard,
                String cutoffMode,
                int officialCutoffYear,
                Map<String, Double> officialCutoffs,
                int autoCutoffMinSample,
                long deletedAtMs,
                @Nullable MarkingRules markingRules,
                @Nullable List<ExamSectionItem> sections) {
            this(id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount, leaderboardTheme,
                    bankQuestionCount, easyEveryNTests, syllabusOutline, topicCount, topicAutoGenEnabled,
                    topicQuestionsPerTest, topicTargetSetsPerTopic, topicDailyCount,
                    consecutiveGenFailures, topicConsecutiveGenFailures,
                    lastFullGeneratedDate, lastTopicGeneratedDate, lastManualGeneratedAtMs,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs,
                    liveTestCount, totalTestCount, subExamCount, accessRule, freeMockLimit, targetExamDate,
                    enableFullTests, enableTopicTests, enablePyqTests, enableLeaderboard,
                    cutoffMode, officialCutoffYear, officialCutoffs, autoCutoffMinSample, deletedAtMs,
                    markingRules, sections, "");
        }

        public AdminExamItem(
                String id,
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String publishMode,
                String generationPrompt,
                String parentExamId,
                String syllabusFileName,
                String syllabusUrl,
                String imageUrl,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String aiPrompt,
                String aiLanguage,
                String aiDifficulty,
                Map<String, Double> cutoffs,
                boolean autoGenerationEnabled,
                String autoGenTime,
                String lastGeneratedDate,
                String lastGenerationStatus,
                String lastGenerationError,
                long lastGenerationTimeMs,
                long syllabusSizeBytes,
                long syllabusUploadedAtMs,
                int displayOrder,
                int autoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                int bankQuestionCount,
                int easyEveryNTests,
                String syllabusOutline,
                int topicCount,
                boolean topicAutoGenEnabled,
                int topicQuestionsPerTest,
                int topicTargetSetsPerTopic,
                int topicDailyCount,
                int consecutiveGenFailures,
                int topicConsecutiveGenFailures,
                String lastFullGeneratedDate,
                String lastTopicGeneratedDate,
                long lastManualGeneratedAtMs,
                String officialSyllabusUrl,
                String syllabusHash,
                long syllabusCheckedAtMs,
                int liveTestCount,
                int totalTestCount,
                int subExamCount,
                String accessRule,
                int freeMockLimit,
                String targetExamDate,
                boolean enableFullTests,
                boolean enableTopicTests,
                boolean enablePyqTests,
                boolean enableLeaderboard,
                String cutoffMode,
                int officialCutoffYear,
                Map<String, Double> officialCutoffs,
                int autoCutoffMinSample,
                long deletedAtMs,
                @Nullable MarkingRules markingRules,
                @Nullable List<ExamSectionItem> sections,
                @Nullable String customPromptNotes) {
            this.id = id != null ? id : "";
            this.examName = examName != null ? examName : "Untitled Exam";
            this.category = category != null && !category.isEmpty() ? category : "General";
            this.timeLimitMinutes = timeLimitMinutes;
            this.questionCount = questionCount;
            this.testNumber = testNumber != null && !testNumber.isEmpty() ? testNumber : "Test 1";
            this.negativeMarkingText = negativeMarkingText != null && !negativeMarkingText.isEmpty() ? negativeMarkingText : "0";
            this.publishMode = publishMode != null && !publishMode.isEmpty() ? publishMode.toLowerCase(Locale.US) : "inherit";
            String resolvedPrompt = (aiPrompt != null && !aiPrompt.trim().isEmpty())
                    ? aiPrompt.trim()
                    : (generationPrompt != null ? generationPrompt : "");
            this.generationPrompt = resolvedPrompt;
            this.aiPrompt = resolvedPrompt;
            this.aiLanguage = normalizeLanguage(aiLanguage);
            this.aiDifficulty = normalizeDifficulty(aiDifficulty);
            this.parentExamId = parentExamId != null ? parentExamId : "";
            this.syllabusFileName = syllabusFileName != null ? syllabusFileName : "";
            this.syllabusUrl = syllabusUrl != null ? syllabusUrl : "";
            this.imageUrl = imageUrl != null ? imageUrl : "";
            String resolvedAvatarUrl = avatarUrl != null && !avatarUrl.trim().isEmpty() ? avatarUrl.trim() : this.imageUrl;
            this.avatarUrl = resolvedAvatarUrl;
            this.avatarEmoji = avatarEmoji != null ? avatarEmoji.trim() : "";
            this.avatarColor = avatarColor;
            this.cutoffs = cutoffs != null && !cutoffs.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(cutoffs))
                    : Collections.emptyMap();
            this.autoGenerationEnabled = autoGenerationEnabled;
            this.autoGenTime = autoGenTime != null && !autoGenTime.trim().isEmpty() ? autoGenTime.trim() : "00:00";
            this.autoGenCount = Math.max(1, Math.min(10, autoGenCount));
            this.lastGeneratedDate = lastGeneratedDate != null ? lastGeneratedDate.trim() : "";
            this.lastGenerationStatus = lastGenerationStatus != null && !lastGenerationStatus.trim().isEmpty() ? lastGenerationStatus.trim() : "idle";
            this.lastGenerationError = lastGenerationError != null ? lastGenerationError.trim() : "";
            this.lastGenerationTimeMs = Math.max(0L, lastGenerationTimeMs);
            this.syllabusSizeBytes = Math.max(0L, syllabusSizeBytes);
            this.syllabusUploadedAtMs = Math.max(0L, syllabusUploadedAtMs);
            this.displayOrder = Math.max(0, displayOrder);
            this.leaderboardTheme = leaderboardTheme != null
                    ? leaderboardTheme
                    : org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY;
            this.bankQuestionCount = bankQuestionCount >= 0 ? bankQuestionCount : -1;
            this.easyEveryNTests = (easyEveryNTests >= 2 && easyEveryNTests <= 10) ? easyEveryNTests : 0;
            this.syllabusOutline = syllabusOutline != null ? syllabusOutline.trim() : "";
            this.topicCount = topicCount >= 0 ? topicCount : -1;
            this.topicAutoGenEnabled = topicAutoGenEnabled;
            this.topicQuestionsPerTest = Math.max(5, Math.min(50, topicQuestionsPerTest > 0 ? topicQuestionsPerTest : 20));
            this.topicTargetSetsPerTopic = Math.max(1, Math.min(10, topicTargetSetsPerTopic > 0 ? topicTargetSetsPerTopic : 3));
            this.topicDailyCount = Math.max(1, Math.min(5, topicDailyCount > 0 ? topicDailyCount : 1));
            this.consecutiveGenFailures = Math.max(0, consecutiveGenFailures);
            this.topicConsecutiveGenFailures = Math.max(0, topicConsecutiveGenFailures);
            this.lastFullGeneratedDate = lastFullGeneratedDate != null ? lastFullGeneratedDate.trim() : "";
            this.lastTopicGeneratedDate = lastTopicGeneratedDate != null ? lastTopicGeneratedDate.trim() : "";
            this.lastManualGeneratedAtMs = Math.max(0L, lastManualGeneratedAtMs);
            this.officialSyllabusUrl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
            this.syllabusHash = syllabusHash != null ? syllabusHash.trim() : "";
            this.syllabusCheckedAtMs = Math.max(0L, syllabusCheckedAtMs);
            this.liveTestCount = liveTestCount >= 0 ? liveTestCount : -1;
            this.totalTestCount = totalTestCount >= 0 ? totalTestCount : -1;
            this.subExamCount = subExamCount >= 0 ? subExamCount : -1;
            String acc = accessRule != null ? accessRule.trim().toLowerCase(Locale.US) : "free";
            this.accessRule = ("premium".equals(acc) || "first_n_free".equals(acc)) ? acc : "free";
            this.freeMockLimit = Math.max(0, freeMockLimit);
            this.targetExamDate = targetExamDate != null ? targetExamDate.trim() : "";
            this.enableFullTests = enableFullTests;
            this.enableTopicTests = enableTopicTests;
            this.enablePyqTests = enablePyqTests;
            this.enableLeaderboard = enableLeaderboard;
            String cMode = cutoffMode != null ? cutoffMode.trim().toLowerCase(Locale.US) : "off";
            this.cutoffMode = ("manual".equals(cMode) || "auto".equals(cMode)) ? cMode : "off";
            this.officialCutoffYear = Math.max(0, officialCutoffYear);
            this.officialCutoffs = officialCutoffs != null && !officialCutoffs.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(officialCutoffs))
                    : Collections.emptyMap();
            this.autoCutoffMinSample = Math.max(5, autoCutoffMinSample > 0 ? autoCutoffMinSample : 30);
            this.deletedAtMs = Math.max(0L, deletedAtMs);
            this.markingRules = markingRules != null
                    ? markingRules
                    : MarkingRules.resolve(questionCount, this.negativeMarkingText);
            this.sections = sections != null && !sections.isEmpty()
                    ? Collections.unmodifiableList(new ArrayList<>(sections))
                    : Collections.emptyList();
            this.customPromptNotes = customPromptNotes != null ? customPromptNotes.trim() : "";
            this.difficultyMode = this.aiDifficulty;
        }

        private static String normalizeLanguage(String raw) {
            String val = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
            if ("english".equals(val) || "hindi".equals(val) || "bilingual".equals(val)) return val;
            return "bilingual";
        }

        private static String normalizeDifficulty(String raw) {
            String val = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
            if ("easy".equals(val) || "medium".equals(val) || "hard".equals(val)
                    || "extra_hard".equals(val) || "mixed".equals(val) || "random".equals(val)
                    || "adaptive".equals(val)) return val;
            return "mixed";
        }

        public Double getCutoffForCategory(String cat) {
            if (cutoffs.isEmpty()) return null;
            String clean = cat != null ? cat.trim() : "";
            for (Map.Entry<String, Double> e : cutoffs.entrySet()) {
                if (e.getKey().equalsIgnoreCase(clean)) {
                    return e.getValue();
                }
            }
            if ("OBC (NCL)".equalsIgnoreCase(clean) && cutoffs.containsKey("OBC")) {
                return cutoffs.get("OBC");
            }
            if ("OBC".equalsIgnoreCase(clean) && cutoffs.containsKey("OBC (NCL)")) {
                return cutoffs.get("OBC (NCL)");
            }
            return null;
        }

        private AdminExamItem rebuild(
                String nextId,
                String nextName,
                String nextCategory,
                int nextTimeLimit,
                int nextQuestionCount,
                String nextTestNumber,
                String nextNegText,
                String nextPublishMode,
                String nextGenPrompt,
                String nextParentExamId,
                String nextSylFileName,
                String nextSylUrl,
                String nextImageUrl,
                String nextAvatarUrl,
                String nextAvatarEmoji,
                int nextAvatarColor,
                String nextAiPrompt,
                String nextAiLanguage,
                String nextAiDifficulty,
                Map<String, Double> nextCutoffs,
                boolean nextAutoGen,
                String nextAutoGenTime,
                long nextSylSizeBytes,
                long nextSylUploadedAtMs,
                int nextAutoGenCount,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme nextTheme,
                int nextEasyEveryNTests,
                String nextSyllabusOutline,
                boolean nextTopicAutoGen,
                int nextTopicQ,
                int nextTopicSets,
                int nextTopicDaily,
                int nextTopicConsecFails,
                String nextOfficialUrl,
                String nextSylHash,
                long nextCheckedAt) {
            return new AdminExamItem(
                    nextId, nextName, nextCategory, nextTimeLimit, nextQuestionCount, nextTestNumber,
                    nextNegText, nextPublishMode, nextGenPrompt, nextParentExamId,
                    nextSylFileName, nextSylUrl, nextImageUrl, nextAvatarUrl, nextAvatarEmoji, nextAvatarColor,
                    nextAiPrompt, nextAiLanguage, nextAiDifficulty, nextCutoffs, nextAutoGen, nextAutoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    nextSylSizeBytes, nextSylUploadedAtMs, displayOrder, nextAutoGenCount, nextTheme, bankQuestionCount,
                    nextEasyEveryNTests, nextSyllabusOutline, topicCount, nextTopicAutoGen, nextTopicQ,
                    nextTopicSets, nextTopicDaily, consecutiveGenFailures, nextTopicConsecFails,
                    lastFullGeneratedDate, lastTopicGeneratedDate, lastManualGeneratedAtMs,
                    nextOfficialUrl, nextSylHash, nextCheckedAt,
                    liveTestCount, totalTestCount, subExamCount, accessRule, freeMockLimit, targetExamDate,
                    enableFullTests, enableTopicTests, enablePyqTests, enableLeaderboard,
                    cutoffMode, officialCutoffYear, officialCutoffs, autoCutoffMinSample, deletedAtMs,
                    markingRules, sections, customPromptNotes);
        }

        public AdminExamItem withAvatar(String nextAvatarUrl, String nextAvatarEmoji, int nextAvatarColor) {
            String cleanUrl = nextAvatarUrl != null ? nextAvatarUrl.trim() : "";
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, cleanUrl, cleanUrl, nextAvatarEmoji, nextAvatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withAiSettings(String nextPrompt, String nextLanguage, String nextDifficulty) {
            return withAiSettings(nextPrompt, nextLanguage, nextDifficulty, easyEveryNTests);
        }

        public AdminExamItem withAiSettings(String nextPrompt, String nextLanguage, String nextDifficulty, int nextEasyEveryNTests) {
            return withAiSettings(nextPrompt, nextLanguage, nextDifficulty, nextEasyEveryNTests, customPromptNotes);
        }

        public AdminExamItem withAiSettings(
                String nextPrompt,
                String nextLanguage,
                String nextDifficulty,
                int nextEasyEveryNTests,
                @Nullable String nextCustomPromptNotes) {
            String p = nextPrompt != null ? nextPrompt.trim() : "";
            String notes = nextCustomPromptNotes != null ? nextCustomPromptNotes.trim() : "";
            return new AdminExamItem(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, p, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    p, nextLanguage, nextDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount, leaderboardTheme, bankQuestionCount,
                    nextEasyEveryNTests, syllabusOutline, topicCount, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, consecutiveGenFailures, topicConsecutiveGenFailures,
                    lastFullGeneratedDate, lastTopicGeneratedDate, lastManualGeneratedAtMs,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs,
                    liveTestCount, totalTestCount, subExamCount, accessRule, freeMockLimit, targetExamDate,
                    enableFullTests, enableTopicTests, enablePyqTests, enableLeaderboard,
                    cutoffMode, officialCutoffYear, officialCutoffs, autoCutoffMinSample, deletedAtMs,
                    markingRules, sections, notes);
        }

        public AdminExamItem withSyllabus(String nextUrl, String nextFileName, long nextSizeBytes, long nextUploadedAtMs) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    nextFileName, nextUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    nextSizeBytes, nextUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withExtendedSettings(
                String nextName,
                String nextCategory,
                int nextTimeLimit,
                int nextQuestionCount,
                String nextNegMarking,
                String nextPublishMode,
                Map<String, Double> nextCutoffs,
                boolean nextAutoGenEnabled,
                String nextAutoGenTime) {
            return withExtendedSettings(
                    nextName, nextCategory, nextTimeLimit, nextQuestionCount, nextNegMarking,
                    nextPublishMode, nextCutoffs, nextAutoGenEnabled, nextAutoGenTime, aiLanguage);
        }

        public AdminExamItem withExtendedSettings(
                String nextName,
                String nextCategory,
                int nextTimeLimit,
                int nextQuestionCount,
                String nextNegMarking,
                String nextPublishMode,
                Map<String, Double> nextCutoffs,
                boolean nextAutoGenEnabled,
                String nextAutoGenTime,
                String nextAiLanguage) {
            return rebuild(
                    id, nextName, nextCategory, nextTimeLimit, nextQuestionCount, testNumber,
                    nextNegMarking, nextPublishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, nextAiLanguage, aiDifficulty, nextCutoffs, nextAutoGenEnabled, nextAutoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withAutoGenCount(int nextAutoGenCount) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, nextAutoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withEasyEveryNTests(int nextEasyEveryNTests) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    nextEasyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withLeaderboardTheme(org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme nextTheme) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, nextTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withTopicAutopilot(
                boolean nextEnabled,
                int nextQuestionsPerTest,
                int nextTargetSets,
                int nextDailyCount) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, nextEnabled, nextQuestionsPerTest,
                    nextTargetSets, nextDailyCount, nextEnabled ? 0 : topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withSyllabusOutline(String nextOutline) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, nextOutline != null ? nextOutline : "", topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withDifficulty(String nextDifficulty) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, nextDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs);
        }

        public AdminExamItem withOfficialSyllabus(String nextOfficialUrl, String nextSyllabusHash, long nextCheckedAtMs) {
            return rebuild(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    syllabusSizeBytes, syllabusUploadedAtMs, autoGenCount, leaderboardTheme,
                    easyEveryNTests, syllabusOutline, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, topicConsecutiveGenFailures,
                    nextOfficialUrl != null ? nextOfficialUrl : "",
                    nextSyllabusHash != null ? nextSyllabusHash : "",
                    Math.max(0L, nextCheckedAtMs));
        }

        public AdminExamItem withPack5AConfig(
                String nextAccessRule,
                int nextFreeMockLimit,
                String nextTargetExamDate,
                boolean nextEnableFullTests,
                boolean nextEnableTopicTests,
                boolean nextEnablePyqTests,
                boolean nextEnableLeaderboard,
                String nextCutoffMode,
                int nextOfficialCutoffYear,
                Map<String, Double> nextOfficialCutoffs,
                int nextAutoCutoffMinSample,
                @Nullable MarkingRules nextMarkingRules,
                @Nullable List<ExamSectionItem> nextSections) {
            return withPack5AConfig(nextAccessRule, nextFreeMockLimit, nextTargetExamDate,
                    nextEnableFullTests, nextEnableTopicTests, nextEnablePyqTests, nextEnableLeaderboard,
                    nextCutoffMode, nextOfficialCutoffYear, nextOfficialCutoffs, nextAutoCutoffMinSample,
                    nextMarkingRules, nextSections, syllabusOutline);
        }

        public AdminExamItem withPack5AConfig(
                String nextAccessRule,
                int nextFreeMockLimit,
                String nextTargetExamDate,
                boolean nextEnableFullTests,
                boolean nextEnableTopicTests,
                boolean nextEnablePyqTests,
                boolean nextEnableLeaderboard,
                String nextCutoffMode,
                int nextOfficialCutoffYear,
                Map<String, Double> nextOfficialCutoffs,
                int nextAutoCutoffMinSample,
                @Nullable MarkingRules nextMarkingRules,
                @Nullable List<ExamSectionItem> nextSections,
                @Nullable String nextSyllabusOutline) {
            return new AdminExamItem(
                    id, examName, category, timeLimitMinutes, questionCount, testNumber,
                    negativeMarkingText, publishMode, generationPrompt, parentExamId,
                    syllabusFileName, syllabusUrl, imageUrl, avatarUrl, avatarEmoji, avatarColor,
                    aiPrompt, aiLanguage, aiDifficulty, cutoffs, autoGenerationEnabled, autoGenTime,
                    lastGeneratedDate, lastGenerationStatus, lastGenerationError, lastGenerationTimeMs,
                    syllabusSizeBytes, syllabusUploadedAtMs, displayOrder, autoGenCount, leaderboardTheme, bankQuestionCount,
                    easyEveryNTests, nextSyllabusOutline != null ? nextSyllabusOutline : syllabusOutline,
                    topicCount, topicAutoGenEnabled, topicQuestionsPerTest,
                    topicTargetSetsPerTopic, topicDailyCount, consecutiveGenFailures, topicConsecutiveGenFailures,
                    lastFullGeneratedDate, lastTopicGeneratedDate, lastManualGeneratedAtMs,
                    officialSyllabusUrl, syllabusHash, syllabusCheckedAtMs,
                    liveTestCount, totalTestCount, subExamCount, nextAccessRule, nextFreeMockLimit, nextTargetExamDate,
                    nextEnableFullTests, nextEnableTopicTests, nextEnablePyqTests, nextEnableLeaderboard,
                    nextCutoffMode, nextOfficialCutoffYear, nextOfficialCutoffs, nextAutoCutoffMinSample, deletedAtMs,
                    nextMarkingRules, nextSections, customPromptNotes);
        }

        public boolean isFullAutoPaused() {
            return !autoGenerationEnabled && (consecutiveGenFailures >= 3
                    || lastGenerationError.contains("AUTO_PAUSED_3_FAILURES"));
        }

        public boolean isTopicAutoPaused() {
            return !topicAutoGenEnabled && (topicConsecutiveGenFailures >= 3
                    || lastGenerationError.contains("TOPIC_AUTO_PAUSED_3_FAILURES"));
        }

        public boolean hasCustomAvatar() {
            return !avatarUrl.isEmpty() || !avatarEmoji.isEmpty() || avatarColor >= 0;
        }

        public boolean isPaused() {
            return "paused".equalsIgnoreCase(publishMode);
        }

        public boolean isDraft() {
            return "draft".equalsIgnoreCase(publishMode);
        }

        public boolean isArchived() {
            return "archived".equalsIgnoreCase(publishMode);
        }

        public static List<AdminExamItem> parseList(JSONArray arr) {
            return EveAdminExamModels.parseExamList(arr);
        }
    }

    public static final class MarkingRules {
        public final double totalMarks;
        public final int questionCount;
        public final int marksPerQuestionNum;
        public final int marksPerQuestionDen;
        public final int wrongPenaltyNum;
        public final int wrongPenaltyDen;
        public final String wrongPenaltyText;
        public final boolean omrFifthOptionEnabled;
        public final int explicitEPenaltyNum;
        public final int explicitEPenaltyDen;
        public final String explicitEPenaltyText;
        public final int blankPenaltyNum;
        public final int blankPenaltyDen;
        public final String blankPenaltyText;
        public final double disqualifyBlankPct;
        public final int extraMinutesForE;
        public final String officialName;
        public final String conductingBoard;
        public final boolean hasOfficialVerified;
        public final boolean officialVerified;

        public MarkingRules(
                double totalMarks,
                int questionCount,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                int wrongPenaltyNum,
                int wrongPenaltyDen,
                String wrongPenaltyText,
                boolean omrFifthOptionEnabled,
                int explicitEPenaltyNum,
                int explicitEPenaltyDen,
                String explicitEPenaltyText,
                int blankPenaltyNum,
                int blankPenaltyDen,
                String blankPenaltyText,
                double disqualifyBlankPct,
                int extraMinutesForE) {
            this(totalMarks, questionCount, marksPerQuestionNum, marksPerQuestionDen,
                    wrongPenaltyNum, wrongPenaltyDen, wrongPenaltyText,
                    omrFifthOptionEnabled, explicitEPenaltyNum, explicitEPenaltyDen, explicitEPenaltyText,
                    blankPenaltyNum, blankPenaltyDen, blankPenaltyText, disqualifyBlankPct, extraMinutesForE,
                    "", "", false, false);
        }

        public MarkingRules(
                double totalMarks,
                int questionCount,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                int wrongPenaltyNum,
                int wrongPenaltyDen,
                String wrongPenaltyText,
                boolean omrFifthOptionEnabled,
                int explicitEPenaltyNum,
                int explicitEPenaltyDen,
                String explicitEPenaltyText,
                int blankPenaltyNum,
                int blankPenaltyDen,
                String blankPenaltyText,
                double disqualifyBlankPct,
                int extraMinutesForE,
                @Nullable String officialName,
                @Nullable String conductingBoard,
                boolean hasOfficialVerified,
                boolean officialVerified) {
            this.officialName = officialName != null ? officialName.trim() : "";
            this.conductingBoard = conductingBoard != null ? conductingBoard.trim() : "";
            this.hasOfficialVerified = hasOfficialVerified;
            this.officialVerified = officialVerified;
            this.questionCount = Math.max(1, questionCount);
            this.marksPerQuestionNum = Math.max(1, marksPerQuestionNum);
            this.marksPerQuestionDen = Math.max(1, marksPerQuestionDen);
            this.totalMarks = totalMarks > 0.0
                    ? totalMarks
                    : ((this.marksPerQuestionNum * (double) this.questionCount) / this.marksPerQuestionDen);
            this.wrongPenaltyNum = Math.max(0, wrongPenaltyNum);
            this.wrongPenaltyDen = Math.max(1, wrongPenaltyDen);
            this.wrongPenaltyText = wrongPenaltyText != null && !wrongPenaltyText.trim().isEmpty()
                    ? wrongPenaltyText.trim()
                    : formatRatio(this.wrongPenaltyNum, this.wrongPenaltyDen);
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            this.explicitEPenaltyNum = Math.max(0, explicitEPenaltyNum);
            this.explicitEPenaltyDen = Math.max(1, explicitEPenaltyDen);
            this.explicitEPenaltyText = explicitEPenaltyText != null && !explicitEPenaltyText.trim().isEmpty()
                    ? explicitEPenaltyText.trim()
                    : formatRatio(this.explicitEPenaltyNum, this.explicitEPenaltyDen);
            this.blankPenaltyNum = Math.max(0, blankPenaltyNum);
            this.blankPenaltyDen = Math.max(1, blankPenaltyDen);
            this.blankPenaltyText = blankPenaltyText != null && !blankPenaltyText.trim().isEmpty()
                    ? blankPenaltyText.trim()
                    : formatRatio(this.blankPenaltyNum, this.blankPenaltyDen);
            this.disqualifyBlankPct = (disqualifyBlankPct >= 1.0 && disqualifyBlankPct <= 100.0) ? disqualifyBlankPct : 10.0;
            this.extraMinutesForE = omrFifthOptionEnabled ? Math.max(0, Math.min(60, extraMinutesForE)) : 0;
        }

        public double marksPerQuestion() {
            return marksPerQuestionNum / (double) Math.max(1, marksPerQuestionDen);
        }

        public double wrongDeductionPerQuestion() {
            return marksPerQuestion() * (wrongPenaltyNum / (double) Math.max(1, wrongPenaltyDen));
        }

        public double blankDeductionPerQuestion() {
            if (!omrFifthOptionEnabled) return 0.0;
            return marksPerQuestion() * (blankPenaltyNum / (double) Math.max(1, blankPenaltyDen));
        }

        public String formatSimulatorSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append(questionCount).append(" Qs = ").append(formatCompactNumber(totalMarks)).append(" marks");
            sb.append(" \u00b7 +").append(formatCompactThreeDecimals(marksPerQuestion()));
            if (wrongPenaltyNum > 0) {
                sb.append(" / wrong -").append(formatCompactThreeDecimals(wrongDeductionPerQuestion()));
            } else {
                sb.append(" / wrong 0");
            }
            if (omrFifthOptionEnabled) {
                if (blankPenaltyNum > 0) {
                    sb.append(" / blank -").append(formatCompactThreeDecimals(blankDeductionPerQuestion()));
                } else {
                    sb.append(" / blank 0");
                }
                sb.append(" \u00b7 >").append(formatCompactNumber(disqualifyBlankPct)).append("% blank disqualifies");
                if (extraMinutesForE > 0) {
                    sb.append(" \u00b7 +").append(extraMinutesForE).append("m for E");
                }
            }
            return sb.toString();
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("totalMarks", totalMarks);
                obj.put("questionCount", questionCount);
                obj.put("marksPerQuestionNum", marksPerQuestionNum);
                obj.put("marksPerQuestionDen", marksPerQuestionDen);
                obj.put("wrongPenaltyNum", wrongPenaltyNum);
                obj.put("wrongPenaltyDen", wrongPenaltyDen);
                obj.put("wrongPenalty", wrongPenaltyText);
                obj.put("wrongPenaltyText", wrongPenaltyText);
                obj.put("omrFifthOptionEnabled", omrFifthOptionEnabled);
                obj.put("explicitEPenaltyNum", explicitEPenaltyNum);
                obj.put("explicitEPenaltyDen", explicitEPenaltyDen);
                obj.put("explicitEPenalty", explicitEPenaltyText);
                obj.put("blankPenaltyNum", blankPenaltyNum);
                obj.put("blankPenaltyDen", blankPenaltyDen);
                obj.put("blankPenalty", blankPenaltyText);
                obj.put("blankPenaltyText", blankPenaltyText);
                obj.put("disqualifyBlankPct", disqualifyBlankPct);
                obj.put("extraMinutesForE", extraMinutesForE);
                if (!officialName.isEmpty()) {
                    obj.put("officialName", officialName);
                }
                if (!conductingBoard.isEmpty()) {
                    obj.put("conductingBoard", conductingBoard);
                }
                if (hasOfficialVerified) {
                    obj.put("officialVerified", officialVerified);
                }
            } catch (Exception ignored) {
            }
            return obj;
        }

        public MarkingRules withOfficialCredentials(
                @Nullable String officialName,
                @Nullable String conductingBoard,
                boolean hasVerified,
                boolean verified) {
            return new MarkingRules(
                    totalMarks, questionCount, marksPerQuestionNum, marksPerQuestionDen,
                    wrongPenaltyNum, wrongPenaltyDen, wrongPenaltyText,
                    omrFifthOptionEnabled, explicitEPenaltyNum, explicitEPenaltyDen, explicitEPenaltyText,
                    blankPenaltyNum, blankPenaltyDen, blankPenaltyText, disqualifyBlankPct, extraMinutesForE,
                    officialName, conductingBoard, hasVerified, verified);
        }

        public static MarkingRules resolve(int questionCount, @Nullable String negativeMarkingText) {
            int safeQ = Math.max(1, questionCount);
            int[] wrongFrac = parseRatio(negativeMarkingText);
            return new MarkingRules(
                    safeQ, safeQ, 1, 1,
                    wrongFrac[0], wrongFrac[1], negativeMarkingText,
                    false, 0, 1, "0", 0, 1, "0", 10.0, 0);
        }

        public static MarkingRules fromJson(@Nullable JSONObject obj, int fallbackQuestions, @Nullable String fallbackNeg) {
            if (obj == null) {
                return resolve(fallbackQuestions, fallbackNeg);
            }
            int qCount = Math.max(1, obj.optInt("questionCount", Math.max(1, fallbackQuestions)));
            double totalMarks = obj.optDouble("totalMarks", 0.0);
            int mpqNum = obj.optInt("marksPerQuestionNum", 0);
            int mpqDen = obj.optInt("marksPerQuestionDen", 1);
            if (mpqNum <= 0 || mpqDen <= 0) {
                if (totalMarks > 0.0) {
                    int[] reduced = reduceFraction((int) Math.round(totalMarks * 100), qCount * 100);
                    mpqNum = reduced[0];
                    mpqDen = reduced[1];
                } else {
                    mpqNum = 1;
                    mpqDen = 1;
                }
            }
            if (totalMarks <= 0.0) {
                totalMarks = (mpqNum * (double) qCount) / Math.max(1, mpqDen);
            }
            int wNum = obj.optInt("wrongPenaltyNum", -1);
            int wDen = obj.optInt("wrongPenaltyDen", 1);
            String wText = obj.optString("wrongPenaltyText", obj.optString("wrongPenalty", ""));
            if (wNum < 0) {
                String src = !wText.isEmpty() ? wText : fallbackNeg;
                int[] wf = parseRatio(src);
                wNum = wf[0];
                wDen = wf[1];
                if (wText.isEmpty()) wText = src;
            }
            boolean omr = obj.optBoolean("omrFifthOptionEnabled", false);
            int eNum = obj.optInt("explicitEPenaltyNum", 0);
            int eDen = obj.optInt("explicitEPenaltyDen", 1);
            String eText = obj.optString("explicitEPenaltyText", obj.optString("explicitEPenalty", "0"));
            if (!obj.has("explicitEPenaltyNum") && !eText.isEmpty()) {
                int[] ef = parseRatio(eText);
                eNum = ef[0];
                eDen = ef[1];
            }
            int bNum = obj.optInt("blankPenaltyNum", -1);
            int bDen = obj.optInt("blankPenaltyDen", 1);
            String bText = obj.optString("blankPenaltyText", obj.optString("blankPenalty", "0"));
            if (bNum < 0) {
                int[] bf = parseRatio(bText);
                bNum = bf[0];
                bDen = bf[1];
            }
            double disq = obj.optDouble("disqualifyBlankPct", 10.0);
            int extra = obj.optInt("extraMinutesForE", 0);
            String offName = obj.optString("officialName", obj.optString("official_name", ""));
            String board = obj.optString("conductingBoard", obj.optString("conducting_board", ""));
            boolean hasVer = obj.has("officialVerified") || obj.has("official_verified");
            boolean ver = obj.optBoolean("officialVerified", obj.optBoolean("official_verified", false));
            return new MarkingRules(
                    totalMarks, qCount, mpqNum, mpqDen,
                    wNum, wDen, wText, omr,
                    eNum, eDen, eText,
                    bNum, bDen, bText,
                    disq, extra,
                    offName, board, hasVer, ver);
        }

        public static int[] parseRatio(@Nullable String raw) {
            String s = raw != null ? raw.trim() : "";
            if (s.isEmpty() || "0".equals(s) || "0.0".equals(s) || "none".equalsIgnoreCase(s)) {
                return new int[] { 0, 1 };
            }
            if (s.contains("/")) {
                String[] parts = s.split("/");
                if (parts.length == 2) {
                    try {
                        int a = Integer.parseInt(parts[0].trim());
                        int b = Integer.parseInt(parts[1].trim());
                        if (a >= 0 && b > 0) return reduceFraction(a, b);
                    } catch (NumberFormatException ignored) {
                    }
                }
                return new int[] { 0, 1 };
            }
            try {
                double d = Double.parseDouble(s);
                if (d <= 0.0 || Double.isNaN(d) || Double.isInfinite(d)) return new int[] { 0, 1 };
                return reduceFraction((int) Math.round(d * 10000), 10000);
            } catch (NumberFormatException ignored) {
                return new int[] { 0, 1 };
            }
        }

        public static int[] reduceFraction(int num, int den) {
            if (den == 0 || num == 0) return new int[] { 0, 1 };
            if (den < 0) {
                num = -num;
                den = -den;
            }
            int a = Math.abs(num);
            int b = Math.abs(den);
            while (b != 0) {
                int t = a % b;
                a = b;
                b = t;
            }
            int g = a == 0 ? 1 : a;
            return new int[] { num / g, den / g };
        }

        private static String formatRatio(int num, int den) {
            if (num <= 0) return "0";
            int[] red = reduceFraction(num, den);
            return red[1] == 1 ? String.valueOf(red[0]) : (red[0] + "/" + red[1]);
        }

        public static String formatCompactNumber(double val) {
            if (Math.abs(val - Math.rint(val)) < 0.001) {
                return String.valueOf((long) Math.rint(val));
            }
            return String.format(Locale.US, "%.2f", val);
        }

        public static String formatCompactThreeDecimals(double val) {
            if (Math.abs(val - Math.rint(val)) < 0.0005) {
                return String.valueOf((long) Math.rint(val));
            }
            String s = String.format(Locale.US, "%.3f", val);
            while (s.contains(".") && (s.endsWith("0") || s.endsWith("."))) {
                s = s.substring(0, s.length() - 1);
            }
            return s;
        }
    }

    public static final class ExamSectionItem {
        public final String id;
        public final String name;
        public final int questionCount;
        public final int marksPerQuestionNum;
        public final int marksPerQuestionDen;
        public final int timeLimitMinutes;

        public ExamSectionItem(
                String id,
                String name,
                int questionCount,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                int timeLimitMinutes) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : "";
            this.questionCount = Math.max(0, questionCount);
            this.marksPerQuestionNum = Math.max(0, marksPerQuestionNum);
            this.marksPerQuestionDen = Math.max(1, marksPerQuestionDen);
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                if (!id.isEmpty()) obj.put("id", id);
                obj.put("name", name);
                obj.put("questionCount", questionCount);
                if (marksPerQuestionNum > 0) {
                    obj.put("marksPerQuestionNum", marksPerQuestionNum);
                    obj.put("marksPerQuestionDen", marksPerQuestionDen);
                }
                if (timeLimitMinutes > 0) {
                    obj.put("timeLimitMinutes", timeLimitMinutes);
                }
            } catch (Exception ignored) {
            }
            return obj;
        }

        public static ExamSectionItem fromJson(@Nullable JSONObject obj, int index) {
            if (obj == null) return new ExamSectionItem("sec_" + (index + 1), "", 0, 0, 1, 0);
            String id = obj.optString("id", "sec_" + (index + 1));
            String name = obj.optString("name", obj.optString("title", ""));
            int qCount = obj.optInt("questionCount", obj.optInt("question_count", 0));
            int mNum = obj.optInt("marksPerQuestionNum", 0);
            int mDen = obj.optInt("marksPerQuestionDen", 1);
            int mins = obj.optInt("timeLimitMinutes", obj.optInt("time_limit_minutes", 0));
            return new ExamSectionItem(id, name, qCount, mNum, mDen, mins);
        }

        public static List<ExamSectionItem> parseList(@Nullable JSONArray arr) {
            List<ExamSectionItem> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                ExamSectionItem sec = fromJson(o, i);
                if (!sec.name.isEmpty()) out.add(sec);
            }
            return out;
        }

        public static JSONArray toJsonArray(@Nullable List<ExamSectionItem> list) {
            JSONArray arr = new JSONArray();
            if (list == null) return arr;
            for (ExamSectionItem sec : list) {
                if (sec != null && !sec.name.trim().isEmpty()) {
                    arr.put(sec.toJson());
                }
            }
            return arr;
        }
    }

    public static final class PresetSubExamBlueprint {
        public final String examName;
        public final String category;
        public final int timeLimitMinutes;
        public final int questionCount;
        public final String negativeMarkingText;
        public final MarkingRules markingRules;
        public final List<ExamSectionItem> sections;

        public PresetSubExamBlueprint(
                String examName,
                String category,
                int timeLimitMinutes,
                int questionCount,
                String negativeMarkingText,
                MarkingRules markingRules,
                List<ExamSectionItem> sections) {
            this.examName = examName != null ? examName.trim() : "";
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.timeLimitMinutes = Math.max(1, timeLimitMinutes);
            this.questionCount = Math.max(1, questionCount);
            this.negativeMarkingText = negativeMarkingText != null ? negativeMarkingText.trim() : "0";
            this.markingRules = markingRules != null ? markingRules : MarkingRules.resolve(this.questionCount, this.negativeMarkingText);
            this.sections = sections != null ? Collections.unmodifiableList(new ArrayList<>(sections)) : Collections.emptyList();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("examName", examName);
                o.put("category", category);
                o.put("timeLimitMinutes", timeLimitMinutes);
                o.put("questionCount", questionCount);
                o.put("negativeMarkingText", negativeMarkingText);
                o.put("markingRules", markingRules.toJson());
                o.put("sections", ExamSectionItem.toJsonArray(sections));
            } catch (Exception ignored) {
            }
            return o;
        }

        public static PresetSubExamBlueprint fromJson(@Nullable JSONObject o, String fallbackCategory, int fallbackMin, int fallbackQ) {
            if (o == null) {
                return new PresetSubExamBlueprint("", fallbackCategory, fallbackMin, fallbackQ, "0", null, null);
            }
            int qs = Math.max(1, o.optInt("questionCount", fallbackQ));
            int mins = Math.max(1, o.optInt("timeLimitMinutes", fallbackMin));
            String neg = o.optString("negativeMarkingText", "0");
            MarkingRules mr = MarkingRules.fromJson(o.optJSONObject("markingRules"), qs, neg);
            List<ExamSectionItem> secs = ExamSectionItem.parseList(o.optJSONArray("sections"));
            return new PresetSubExamBlueprint(
                    o.optString("examName", ""),
                    o.optString("category", fallbackCategory),
                    mins, qs, mr.wrongPenaltyText, mr, secs);
        }
    }

    public static final class ExamPresetItem {
        public final String id;
        public final String slug;
        public final String name;
        public final String category;
        public final String region;
        public final boolean isBundle;
        public final int timeLimitMinutes;
        public final int questionCount;
        public final String negativeMarkingText;
        public final String aiLanguage;
        public final String avatarEmoji;
        public final int avatarColor;
        public final String officialSourceUrl;
        public final String verifiedOn;
        public final boolean isStale;
        public final MarkingRules markingRules;
        public final List<ExamSectionItem> sections;
        public final Map<String, Double> cutoffs;
        public final int officialCutoffYear;
        public final Map<String, Double> officialCutoffs;
        public final List<PresetSubExamBlueprint> bundleSubExams;

        public ExamPresetItem(
                String id,
                String slug,
                String name,
                String category,
                String region,
                boolean isBundle,
                int timeLimitMinutes,
                int questionCount,
                String negativeMarkingText,
                String aiLanguage,
                String avatarEmoji,
                int avatarColor,
                String officialSourceUrl,
                String verifiedOn,
                boolean isStale,
                MarkingRules markingRules,
                List<ExamSectionItem> sections,
                Map<String, Double> cutoffs,
                int officialCutoffYear,
                Map<String, Double> officialCutoffs,
                List<PresetSubExamBlueprint> bundleSubExams) {
            this.id = id != null ? id : "";
            this.slug = slug != null ? slug : "";
            this.name = name != null ? name : "";
            this.category = category != null && !category.isEmpty() ? category : "General";
            this.region = "Rajasthan".equalsIgnoreCase(region) ? "Rajasthan" : "India";
            this.isBundle = isBundle;
            this.timeLimitMinutes = Math.max(1, timeLimitMinutes);
            this.questionCount = Math.max(1, questionCount);
            this.negativeMarkingText = negativeMarkingText != null ? negativeMarkingText : "0";
            this.aiLanguage = aiLanguage != null && !aiLanguage.isEmpty() ? aiLanguage : "bilingual";
            this.avatarEmoji = avatarEmoji != null ? avatarEmoji.trim() : "";
            this.avatarColor = avatarColor;
            this.officialSourceUrl = officialSourceUrl != null ? officialSourceUrl.trim() : "";
            this.verifiedOn = verifiedOn != null ? verifiedOn.trim() : "";
            this.isStale = isStale || isDateStale(this.verifiedOn, System.currentTimeMillis());
            this.markingRules = markingRules != null ? markingRules : MarkingRules.resolve(this.questionCount, this.negativeMarkingText);
            this.sections = sections != null ? Collections.unmodifiableList(new ArrayList<>(sections)) : Collections.emptyList();
            this.cutoffs = cutoffs != null && !cutoffs.isEmpty() ? Collections.unmodifiableMap(new LinkedHashMap<>(cutoffs)) : Collections.emptyMap();
            this.officialCutoffYear = Math.max(0, officialCutoffYear);
            this.officialCutoffs = officialCutoffs != null && !officialCutoffs.isEmpty() ? Collections.unmodifiableMap(new LinkedHashMap<>(officialCutoffs)) : Collections.emptyMap();
            this.bundleSubExams = bundleSubExams != null ? Collections.unmodifiableList(new ArrayList<>(bundleSubExams)) : Collections.emptyList();
        }

        public static boolean isDateStale(@Nullable String verifiedOn, long nowMs) {
            String clean = verifiedOn != null ? verifiedOn.trim() : "";
            if (clean.length() < 10) return true;
            try {
                java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US);
                fmt.setLenient(false);
                java.util.Date parsed = fmt.parse(clean.substring(0, 10));
                if (parsed == null) return true;
                long ageMs = nowMs - parsed.getTime();
                return ageMs > (365L * 24L * 60L * 60L * 1000L);
            } catch (Exception ignored) {
                return true;
            }
        }

        public static ExamPresetItem fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new ExamPresetItem("", "", "", "General", "India", false, 60, 100, "0",
                        "bilingual", "", -1, "", "", true, null, null, null, 0, null, null);
            }
            int qCount = Math.max(1, o.optInt("questionCount", o.optInt("default_question_count", 100)));
            int mins = Math.max(1, o.optInt("timeLimitMinutes", o.optInt("default_time_limit_minutes", 60)));
            String neg = EveAdminSystemModels.clean(o, "negativeMarkingText", "0");
            String cat = EveAdminSystemModels.clean(o, "category", "General");
            MarkingRules mr = MarkingRules.fromJson(o.optJSONObject("markingRules"), qCount, neg);
            List<ExamSectionItem> secs = ExamSectionItem.parseList(o.optJSONArray("sections"));
            Map<String, Double> cut = EveAdminExamModels.parseFlexibleCutoffs(o.optJSONObject("cutoffs"));
            Map<String, Double> offCut = EveAdminExamModels.parseFlexibleCutoffs(o.optJSONObject("officialCutoffs"));
            List<PresetSubExamBlueprint> subs = new ArrayList<>();
            JSONArray subArr = o.optJSONArray("bundleSubExams");
            if (subArr != null) {
                for (int i = 0; i < subArr.length(); i++) {
                    JSONObject so = subArr.optJSONObject(i);
                    if (so == null) continue;
                    PresetSubExamBlueprint bp = PresetSubExamBlueprint.fromJson(so, cat, mins, qCount);
                    if (!bp.examName.isEmpty()) subs.add(bp);
                }
            }
            String verifiedOn = EveAdminSystemModels.clean(o, "verifiedOn", EveAdminSystemModels.clean(o, "verified_on", ""));
            boolean stale = o.has("isStale") ? o.optBoolean("isStale", false) : isDateStale(verifiedOn, System.currentTimeMillis());
            return new ExamPresetItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "slug", ""),
                    EveAdminSystemModels.clean(o, "name", ""),
                    cat,
                    EveAdminSystemModels.clean(o, "region", "India"),
                    o.optBoolean("isBundle", false) || !subs.isEmpty(),
                    mins, qCount, mr.wrongPenaltyText,
                    EveAdminSystemModels.clean(o, "aiLanguage", "bilingual"),
                    EveAdminSystemModels.clean(o, "avatarEmoji", ""),
                    o.isNull("avatarColor") ? -1 : o.optInt("avatarColor", -1),
                    EveAdminSystemModels.clean(o, "officialSourceUrl", EveAdminSystemModels.clean(o, "official_source_url", "")),
                    verifiedOn, stale, mr, secs, cut,
                    Math.max(0, o.optInt("officialCutoffYear", o.optInt("official_cutoff_year", 0))),
                    offCut, subs);
        }

        public static List<ExamPresetItem> parseList(@Nullable JSONArray arr) {
            List<ExamPresetItem> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                ExamPresetItem item = fromJson(o);
                if (!item.name.isEmpty()) out.add(item);
            }
            return out;
        }
    }

    public static final class AiExistingExamMatch {
        public final String id;
        public final String name;

        public AiExistingExamMatch(String id, String name) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : "";
        }

        @Nullable
        public static AiExistingExamMatch fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            String id = EveAdminSystemModels.clean(o, "id", "");
            String name = EveAdminSystemModels.clean(o, "name", "");
            if (id.isEmpty() && name.isEmpty()) return null;
            return new AiExistingExamMatch(id, name);
        }
    }

    public static final class AiExamSection {
        public final String name;
        public final int questionCount;
        public final double marks;
        public final int timeMinutes;

        public AiExamSection(String name, int questionCount, double marks, int timeMinutes) {
            this.name = name != null ? name.trim() : "";
            this.questionCount = Math.max(0, questionCount);
            this.marks = marks > 0.0 && !Double.isNaN(marks) && !Double.isInfinite(marks) ? marks : 0.0;
            this.timeMinutes = Math.max(0, timeMinutes);
        }

        public ExamSectionItem toExamSectionItem(int index) {
            int mpqNum = 0;
            int mpqDen = 1;
            if (questionCount > 0 && marks > 0.0) {
                int[] red = MarkingRules.reduceFraction((int) Math.round(marks * 100.0), questionCount * 100);
                mpqNum = red[0];
                mpqDen = red[1];
            }
            return new ExamSectionItem("ai_sec_" + (index + 1), name, questionCount, mpqNum, mpqDen, timeMinutes);
        }

        public static List<AiExamSection> parseList(@Nullable JSONArray arr) {
            List<AiExamSection> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = EveAdminSystemModels.clean(o, "name", "");
                if (name.isEmpty()) continue;
                int qs = o.isNull("questionCount") ? 0 : o.optInt("questionCount", 0);
                double marks = o.isNull("marks") ? 0.0 : o.optDouble("marks", 0.0);
                int mins = o.isNull("timeMinutes") ? 0 : o.optInt("timeMinutes", 0);
                out.add(new AiExamSection(name, qs, marks, mins));
            }
            return out;
        }
    }

    public static final class AiDocumentCandidate {
        public final String url;
        public final String label;
        public final String kind;
        public final String pageRange;
        public final String source;

        public AiDocumentCandidate(String url, String label, String kind, String pageRange, String source) {
            this.url = url != null ? url.trim() : "";
            this.label = label != null ? label.trim() : "";
            this.kind = kind != null ? kind.trim() : "";
            this.pageRange = pageRange != null ? pageRange.trim() : "";
            this.source = source != null ? source.trim() : "";
        }

        public static List<AiDocumentCandidate> parseList(@Nullable JSONArray arr) {
            List<AiDocumentCandidate> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String u = EveAdminSystemModels.clean(o, "url", "");
                if (u.isEmpty()) continue;
                out.add(new AiDocumentCandidate(
                        u,
                        EveAdminSystemModels.clean(o, "label", ""),
                        EveAdminSystemModels.clean(o, "kind", ""),
                        EveAdminSystemModels.clean(o, "pageRange", ""),
                        EveAdminSystemModels.clean(o, "source", "")));
            }
            return out;
        }
    }

    private static List<String> parseCleanStringList(@Nullable JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            if (arr.isNull(i)) continue;
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty() && !out.contains(s)) {
                out.add(s);
            }
        }
        return out;
    }

    public static final class AiExamSubPaper {
        public final String examName;
        public final String officialName;
        public final String conductingBoard;
        public final String category;
        public final String post;
        public final String department;
        public final String level;
        public final String stage;
        public final String paper;
        public final String paperRole;
        public final String subject;
        public final String sectionLabel;
        public final int officialYear;
        public final int questionCount;
        public final double totalMarks;
        public final int timeLimitMinutes;
        public final boolean isUntimed;
        public final boolean timeUnknown;
        public final String marksPerQuestion;
        public final int marksPerQuestionNum;
        public final int marksPerQuestionDen;
        public final String negativeMarkFraction;
        public final int negativeMarkNum;
        public final int negativeMarkDen;
        public final boolean hasExplicitNegativeMark;
        public final boolean negativeMarkUnknown;
        public final List<AiExamSection> sections;
        public final String syllabusOutline;
        public final String officialSyllabusUrl;
        public final String officialWebsiteUrl;
        public final List<String> sourceUrls;
        public final List<AiDocumentCandidate> documentCandidates;
        public final List<String> availablePapers;
        public final List<String> availableSubjects;
        public final String syllabusPageRange;
        public final String instructions;
        public final int omrFifthOptionExtraMinutes;
        public final boolean hasExplicitOmrExtraMinutes;
        public final boolean advisoryFifthOptionSuggested;
        public final String advisoryFifthOptionReason;
        public final String verificationStatus;
        public final String captureMethod;
        public final boolean totalsUnknown;

        public AiExamSubPaper(
                String examName,
                String category,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections) {
            this(examName, examName, "", category, "", "", "", "", "", "", "", "", 0,
                    questionCount, totalMarks, timeLimitMinutes,
                    marksPerQuestion, marksPerQuestionNum, marksPerQuestionDen,
                    negativeMarkFraction, negativeMarkNum, negativeMarkDen,
                    sections, "", "", "", null, "", "",
                    0, false, "", "unverified", "",
                    questionCount <= 0 || totalMarks <= 0.0 || timeLimitMinutes <= 0);
        }

        public AiExamSubPaper(
                String examName,
                String officialName,
                String conductingBoard,
                String category,
                String post,
                String department,
                String level,
                String stage,
                String paper,
                String paperRole,
                String subject,
                String sectionLabel,
                int officialYear,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String syllabusOutline,
                String officialSyllabusUrl,
                String officialWebsiteUrl,
                @Nullable List<String> sourceUrls,
                String syllabusPageRange,
                String instructions,
                int omrFifthOptionExtraMinutes,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                String verificationStatus,
                String captureMethod,
                boolean totalsUnknown) {
            this(examName, officialName, conductingBoard, category, post, department, level, stage,
                    paper, paperRole, subject, sectionLabel, officialYear,
                    questionCount, totalMarks, timeLimitMinutes, false, timeLimitMinutes <= 0,
                    marksPerQuestion, marksPerQuestionNum, marksPerQuestionDen,
                    negativeMarkFraction, negativeMarkNum, negativeMarkDen,
                    sections, syllabusOutline, officialSyllabusUrl, officialWebsiteUrl,
                    sourceUrls, null, null, null, syllabusPageRange, instructions,
                    omrFifthOptionExtraMinutes, omrFifthOptionExtraMinutes > 0,
                    advisoryFifthOptionSuggested, advisoryFifthOptionReason,
                    verificationStatus, captureMethod, totalsUnknown);
        }

        public AiExamSubPaper(
                String examName,
                String officialName,
                String conductingBoard,
                String category,
                String post,
                String department,
                String level,
                String stage,
                String paper,
                String paperRole,
                String subject,
                String sectionLabel,
                int officialYear,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                boolean isUntimed,
                boolean timeUnknown,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String syllabusOutline,
                String officialSyllabusUrl,
                String officialWebsiteUrl,
                @Nullable List<String> sourceUrls,
                @Nullable List<AiDocumentCandidate> documentCandidates,
                @Nullable List<String> availablePapers,
                @Nullable List<String> availableSubjects,
                String syllabusPageRange,
                String instructions,
                int omrFifthOptionExtraMinutes,
                boolean hasExplicitOmrExtraMinutes,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                String verificationStatus,
                String captureMethod,
                boolean totalsUnknown) {
            this.examName = examName != null ? examName.trim() : "";
            this.officialName = officialName != null && !officialName.trim().isEmpty() ? officialName.trim() : this.examName;
            this.conductingBoard = conductingBoard != null ? conductingBoard.trim() : "";
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.post = post != null ? post.trim() : "";
            this.department = department != null ? department.trim() : "";
            this.level = level != null ? level.trim() : "";
            this.stage = stage != null ? stage.trim() : "";
            this.paper = paper != null ? paper.trim() : "";
            this.paperRole = paperRole != null ? paperRole.trim() : "";
            this.subject = subject != null ? subject.trim() : "";
            this.sectionLabel = sectionLabel != null ? sectionLabel.trim() : "";
            this.officialYear = (officialYear >= 1990 && officialYear <= 2100) ? officialYear : 0;
            this.questionCount = Math.max(0, questionCount);
            this.totalMarks = totalMarks > 0.0 ? totalMarks : 0.0;
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
            this.isUntimed = isUntimed;
            this.timeUnknown = !isUntimed && (timeUnknown || this.timeLimitMinutes <= 0);
            this.marksPerQuestionNum = Math.max(0, marksPerQuestionNum);
            this.marksPerQuestionDen = Math.max(1, marksPerQuestionDen);
            this.marksPerQuestion = marksPerQuestion != null ? marksPerQuestion.trim() : "";
            String cleanNeg = negativeMarkFraction != null ? negativeMarkFraction.trim() : "";
            this.negativeMarkFraction = cleanNeg;
            this.hasExplicitNegativeMark = !cleanNeg.isEmpty();
            this.negativeMarkUnknown = !this.hasExplicitNegativeMark;
            this.negativeMarkNum = Math.max(0, negativeMarkNum);
            this.negativeMarkDen = Math.max(1, negativeMarkDen);
            this.sections = sections != null ? Collections.unmodifiableList(new ArrayList<>(sections)) : Collections.emptyList();
            this.syllabusOutline = syllabusOutline != null ? syllabusOutline.trim() : "";
            this.officialSyllabusUrl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
            this.officialWebsiteUrl = officialWebsiteUrl != null ? officialWebsiteUrl.trim() : "";
            this.sourceUrls = sourceUrls != null ? Collections.unmodifiableList(new ArrayList<>(sourceUrls)) : Collections.emptyList();
            this.documentCandidates = documentCandidates != null ? Collections.unmodifiableList(new ArrayList<>(documentCandidates)) : Collections.emptyList();
            this.availablePapers = availablePapers != null ? Collections.unmodifiableList(new ArrayList<>(availablePapers)) : Collections.emptyList();
            this.availableSubjects = availableSubjects != null ? Collections.unmodifiableList(new ArrayList<>(availableSubjects)) : Collections.emptyList();
            this.syllabusPageRange = syllabusPageRange != null ? syllabusPageRange.trim() : "";
            this.instructions = instructions != null ? instructions.trim() : "";
            this.hasExplicitOmrExtraMinutes = hasExplicitOmrExtraMinutes;
            this.omrFifthOptionExtraMinutes = hasExplicitOmrExtraMinutes ? Math.max(0, Math.min(60, omrFifthOptionExtraMinutes)) : 0;
            this.advisoryFifthOptionSuggested = advisoryFifthOptionSuggested;
            this.advisoryFifthOptionReason = advisoryFifthOptionReason != null ? advisoryFifthOptionReason.trim() : "";
            this.verificationStatus = normalizeOfficialVerificationStatus(verificationStatus);
            this.captureMethod = captureMethod != null ? captureMethod.trim() : "";
            // R3: Explicit untimed exams are NOT missing duration!
            this.totalsUnknown = totalsUnknown || this.questionCount <= 0 || this.totalMarks <= 0.0 || (!this.isUntimed && this.timeLimitMinutes <= 0);
        }

        public PresetSubExamBlueprint toBlueprint() {
            // Strictly keep omrFifthOptionEnabled = false (advisory only)
            String effectiveNeg = hasExplicitNegativeMark ? negativeMarkFraction : "0";
            int safeQs = Math.max(1, questionCount);
            double safeMarks = totalMarks > 0.0 ? totalMarks : safeQs;
            int safeMins = isUntimed ? 0 : Math.max(1, timeLimitMinutes);
            MarkingRules mr = new MarkingRules(
                    safeMarks,
                    safeQs,
                    Math.max(1, marksPerQuestionNum),
                    Math.max(1, marksPerQuestionDen),
                    hasExplicitNegativeMark ? negativeMarkNum : 0,
                    hasExplicitNegativeMark ? negativeMarkDen : 1,
                    effectiveNeg,
                    false,
                    0, 1, "0",
                    0, 1, "0",
                    10.0,
                    0);
            List<ExamSectionItem> convertedSections = new ArrayList<>();
            for (int i = 0; i < sections.size(); i++) {
                convertedSections.add(sections.get(i).toExamSectionItem(i));
            }
            return new PresetSubExamBlueprint(
                    examName,
                    category,
                    safeMins,
                    safeQs,
                    effectiveNeg,
                    mr,
                    convertedSections);
        }

        public static List<AiExamSubPaper> parseList(@Nullable JSONArray arr, String fallbackCat) {
            List<AiExamSubPaper> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = EveAdminSystemModels.clean(o, "examName", "");
                if (name.isEmpty()) {
                    name = EveAdminSystemModels.clean(o, "paper", "");
                }
                if (name.isEmpty()) continue;
                int qs = o.isNull("questionCount") ? 0 : Math.max(0, o.optInt("questionCount", 0));
                double marks = o.isNull("totalMarks") ? 0.0 : Math.max(0.0, o.optDouble("totalMarks", 0.0));
                boolean isUntimed = !o.isNull("isUntimed") && o.optBoolean("isUntimed", false);
                int mins = o.isNull("timeLimitMinutes") ? 0 : Math.max(0, o.optInt("timeLimitMinutes", 0));
                boolean timeUnknown = !isUntimed && (o.optBoolean("timeUnknown", false) || mins <= 0);
                boolean totalsUnknown = o.optBoolean("totalsUnknown", false) || qs <= 0 || marks <= 0.0 || (!isUntimed && mins <= 0);
                String mpq = o.isNull("marksPerQuestion")
                        ? ""
                        : EveAdminSystemModels.clean(o, "marksPerQuestion", "");
                int[] mpqFrac = mpq.isEmpty() ? new int[] { 0, 1 } : MarkingRules.parseRatio(mpq);
                int mpqNum = !mpq.isEmpty() ? o.optInt("marksPerQuestionNum", Math.max(1, mpqFrac[0])) : 0;
                int mpqDen = !mpq.isEmpty() ? o.optInt("marksPerQuestionDen", Math.max(1, mpqFrac[1])) : 1;
                String neg = (o.isNull("negativeMarkFraction") || o.optBoolean("negativeMarkUnknown", false))
                        ? ""
                        : EveAdminSystemModels.clean(o, "negativeMarkFraction", "");
                int[] negFrac = neg.isEmpty() ? new int[] { 0, 1 } : MarkingRules.parseRatio(neg);
                int negNum = !neg.isEmpty() ? o.optInt("negativeMarkNum", negFrac[0]) : 0;
                int negDen = !neg.isEmpty() ? o.optInt("negativeMarkDen", Math.max(1, negFrac[1])) : 1;
                List<String> srcUrls = parseCleanStringList(o.optJSONArray("sourceUrls"));
                List<AiDocumentCandidate> docCands = AiDocumentCandidate.parseList(o.optJSONArray("documentCandidates"));
                List<String> availPapers = parseCleanStringList(o.optJSONArray("availablePapers"));
                List<String> availSubjects = parseCleanStringList(o.optJSONArray("availableSubjects"));
                JSONObject adv = o.optJSONObject("advisoryFifthOption");
                boolean advSuggested = adv != null && adv.optBoolean("suggested", false);
                String advReason = adv != null ? EveAdminSystemModels.clean(adv, "reason", "") : "";
                boolean explicitExtra = o.has("omrFifthOptionExtraMinutes")
                        && !o.isNull("omrFifthOptionExtraMinutes")
                        && !o.optBoolean("omrExtraMinutesUnknown", false);
                int extraMin = explicitExtra
                        ? Math.max(0, Math.min(60, o.optInt("omrFifthOptionExtraMinutes", 0)))
                        : 0;
                String outline = EveAdminSystemModels.clean(o, "syllabusOutline", "");
                if (outline.isEmpty()) outline = EveAdminSystemModels.clean(o, "topicsSummary", "");
                if (outline.isEmpty()) outline = EveAdminSystemModels.clean(o, "syllabus_outline", "");
                out.add(new AiExamSubPaper(
                        name,
                        EveAdminSystemModels.clean(o, "officialName", name),
                        EveAdminSystemModels.clean(o, "conductingBoard", ""),
                        EveAdminSystemModels.clean(o, "category", fallbackCat),
                        EveAdminSystemModels.clean(o, "post", ""),
                        EveAdminSystemModels.clean(o, "department", ""),
                        EveAdminSystemModels.clean(o, "level", ""),
                        EveAdminSystemModels.clean(o, "stage", ""),
                        EveAdminSystemModels.clean(o, "paper", ""),
                        EveAdminSystemModels.clean(o, "paperRole", ""),
                        EveAdminSystemModels.clean(o, "subject", ""),
                        EveAdminSystemModels.clean(o, "sectionLabel", ""),
                        o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0)),
                        qs, marks, mins, isUntimed, timeUnknown,
                        mpq, Math.max(0, mpqNum), Math.max(1, mpqDen),
                        neg, Math.max(0, negNum), Math.max(1, negDen),
                        AiExamSection.parseList(o.optJSONArray("sections")),
                        outline,
                        EveAdminSystemModels.clean(o, "officialSyllabusUrl", ""),
                        EveAdminSystemModels.clean(o, "officialWebsiteUrl", ""),
                        srcUrls, docCands, availPapers, availSubjects,
                        EveAdminSystemModels.clean(o, "syllabusPageRange", ""),
                        EveAdminSystemModels.clean(o, "instructions", ""),
                        extraMin, explicitExtra,
                        advSuggested,
                        advReason,
                        EveAdminSystemModels.clean(o, "verificationStatus", "unverified"),
                        EveAdminSystemModels.clean(o, "captureMethod", ""),
                        totalsUnknown));
            }
            return out;
        }
    }

    public static final class AiExamLookupResult {
        public final String officialName;
        public final String conductingBoard;
        public final String category;
        public final String post;
        public final String department;
        public final String level;
        public final String stage;
        public final String paper;
        public final String paperRole;
        public final String subject;
        public final String sectionLabel;
        public final String instructions;
        public final String syllabusPageRange;
        public final boolean isBundle;
        public final List<AiExamSubPaper> subExams;
        public final int questionCount;
        public final double totalMarks;
        public final int timeLimitMinutes;
        public final int baseTimeLimitMinutes;
        public final boolean isUntimed;
        public final boolean timeUnknown;
        public final int omrFifthOptionExtraMinutes;
        public final boolean hasExplicitOmrExtraMinutes;
        public final boolean totalsUnknown;
        public final String marksPerQuestion;
        public final int marksPerQuestionNum;
        public final int marksPerQuestionDen;
        public final String negativeMarkFraction;
        public final int negativeMarkNum;
        public final int negativeMarkDen;
        public final boolean hasExplicitNegativeMark;
        public final boolean negativeMarkUnknown;
        public final List<AiExamSection> sections;
        public final String syllabusOutline;
        public final String officialWebsiteUrl;
        public final String officialSyllabusUrl;
        public final List<String> sourceUrls;
        public final List<AiDocumentCandidate> documentCandidates;
        public final List<String> availablePapers;
        public final List<String> availableSubjects;
        public final String verificationStatus;
        public final String captureMethod;
        public final String failureReason;
        public final boolean isVerified;
        public final boolean verifiedByLiveFetch;
        public final String verificationWarning;
        public final boolean scannedOrGarbled;
        public final int officialYear;
        public final boolean advisoryFifthOptionSuggested;
        public final String advisoryFifthOptionReason;
        @Nullable public final AiExistingExamMatch existingMatch;
        public final boolean groundingUnavailable;
        public final String message;
        public final String modelUsed;
        public final String promptVersion;
        public final boolean cached;
        public final long fetchedAt;

        /** True when lookup describes multiple independent paper candidates requiring explicit selection. */
        public boolean isMultiPaper() {
            return subExams.size() > 1 || (isBundle && !subExams.isEmpty());
        }

        public AiExamLookupResult(
                String officialName,
                String conductingBoard,
                String category,
                boolean isBundle,
                List<AiExamSubPaper> subExams,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String officialWebsiteUrl,
                String officialSyllabusUrl,
                List<String> sourceUrls,
                boolean isVerified,
                String verificationWarning,
                boolean scannedOrGarbled,
                int officialYear,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable AiExistingExamMatch existingMatch,
                boolean groundingUnavailable,
                String message,
                String modelUsed,
                String promptVersion,
                boolean cached,
                long fetchedAt) {
            this(officialName, conductingBoard, category, isBundle, subExams,
                    questionCount, totalMarks, timeLimitMinutes, timeLimitMinutes,
                    advisoryFifthOptionSuggested ? 10 : 0, false,
                    marksPerQuestion, marksPerQuestionNum, marksPerQuestionDen,
                    negativeMarkFraction, negativeMarkNum, negativeMarkDen,
                    sections, officialWebsiteUrl, officialSyllabusUrl, sourceUrls,
                    isVerified, false, verificationWarning, scannedOrGarbled, officialYear,
                    advisoryFifthOptionSuggested, advisoryFifthOptionReason, existingMatch,
                    groundingUnavailable, message, modelUsed, promptVersion, cached, fetchedAt);
        }

        public AiExamLookupResult(
                String officialName,
                String conductingBoard,
                String category,
                boolean isBundle,
                List<AiExamSubPaper> subExams,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                int baseTimeLimitMinutes,
                int omrFifthOptionExtraMinutes,
                boolean totalsUnknown,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String officialWebsiteUrl,
                String officialSyllabusUrl,
                List<String> sourceUrls,
                boolean isVerified,
                boolean verifiedByLiveFetch,
                String verificationWarning,
                boolean scannedOrGarbled,
                int officialYear,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable AiExistingExamMatch existingMatch,
                boolean groundingUnavailable,
                String message,
                String modelUsed,
                String promptVersion,
                boolean cached,
                long fetchedAt) {
            this(officialName, conductingBoard, category, isBundle, subExams,
                    questionCount, totalMarks, timeLimitMinutes, baseTimeLimitMinutes,
                    omrFifthOptionExtraMinutes, totalsUnknown,
                    marksPerQuestion, marksPerQuestionNum, marksPerQuestionDen,
                    negativeMarkFraction, negativeMarkNum, negativeMarkDen,
                    sections, officialWebsiteUrl, officialSyllabusUrl, sourceUrls,
                    isVerified, verifiedByLiveFetch, verificationWarning, scannedOrGarbled,
                    officialYear, advisoryFifthOptionSuggested, advisoryFifthOptionReason,
                    existingMatch, groundingUnavailable, message, modelUsed,
                    promptVersion, cached, fetchedAt, "");
        }

        public AiExamLookupResult(
                String officialName,
                String conductingBoard,
                String category,
                boolean isBundle,
                List<AiExamSubPaper> subExams,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                int baseTimeLimitMinutes,
                int omrFifthOptionExtraMinutes,
                boolean totalsUnknown,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String officialWebsiteUrl,
                String officialSyllabusUrl,
                List<String> sourceUrls,
                boolean isVerified,
                boolean verifiedByLiveFetch,
                String verificationWarning,
                boolean scannedOrGarbled,
                int officialYear,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable AiExistingExamMatch existingMatch,
                boolean groundingUnavailable,
                String message,
                String modelUsed,
                String promptVersion,
                boolean cached,
                long fetchedAt,
                String syllabusOutline) {
            this(officialName, conductingBoard, category, isBundle, subExams,
                    questionCount, totalMarks, timeLimitMinutes, baseTimeLimitMinutes,
                    omrFifthOptionExtraMinutes, totalsUnknown,
                    marksPerQuestion, marksPerQuestionNum, marksPerQuestionDen,
                    negativeMarkFraction, negativeMarkNum, negativeMarkDen,
                    sections, officialWebsiteUrl, officialSyllabusUrl, sourceUrls,
                    isVerified, verifiedByLiveFetch, verificationWarning, scannedOrGarbled,
                    officialYear, advisoryFifthOptionSuggested, advisoryFifthOptionReason,
                    existingMatch, groundingUnavailable, message, modelUsed,
                    promptVersion, cached, fetchedAt, syllabusOutline,
                    isVerified ? "verified_official" : "unverified", "", "");
        }

        public AiExamLookupResult(
                String officialName,
                String conductingBoard,
                String category,
                boolean isBundle,
                List<AiExamSubPaper> subExams,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                int baseTimeLimitMinutes,
                int omrFifthOptionExtraMinutes,
                boolean totalsUnknown,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String officialWebsiteUrl,
                String officialSyllabusUrl,
                List<String> sourceUrls,
                boolean isVerified,
                boolean verifiedByLiveFetch,
                String verificationWarning,
                boolean scannedOrGarbled,
                int officialYear,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable AiExistingExamMatch existingMatch,
                boolean groundingUnavailable,
                String message,
                String modelUsed,
                String promptVersion,
                boolean cached,
                long fetchedAt,
                String syllabusOutline,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String failureReason) {
            this(officialName, conductingBoard, category,
                    "", "", "", "", "", "", "", "", "", "",
                    isBundle, subExams,
                    questionCount, totalMarks, timeLimitMinutes, baseTimeLimitMinutes,
                    false, timeLimitMinutes <= 0,
                    omrFifthOptionExtraMinutes, omrFifthOptionExtraMinutes > 0,
                    totalsUnknown,
                    marksPerQuestion, marksPerQuestionNum, marksPerQuestionDen,
                    negativeMarkFraction, negativeMarkNum, negativeMarkDen,
                    sections, officialWebsiteUrl, officialSyllabusUrl,
                    sourceUrls, null, null, null,
                    isVerified, verifiedByLiveFetch, verificationWarning, scannedOrGarbled,
                    officialYear, advisoryFifthOptionSuggested, advisoryFifthOptionReason,
                    existingMatch, groundingUnavailable, message, modelUsed,
                    promptVersion, cached, fetchedAt, syllabusOutline,
                    verificationStatus, captureMethod, failureReason);
        }

        public AiExamLookupResult(
                String officialName,
                String conductingBoard,
                String category,
                String post,
                String department,
                String level,
                String stage,
                String paper,
                String paperRole,
                String subject,
                String sectionLabel,
                String instructions,
                String syllabusPageRange,
                boolean isBundle,
                List<AiExamSubPaper> subExams,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                int baseTimeLimitMinutes,
                boolean isUntimed,
                boolean timeUnknown,
                int omrFifthOptionExtraMinutes,
                boolean hasExplicitOmrExtraMinutes,
                boolean totalsUnknown,
                String marksPerQuestion,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                String negativeMarkFraction,
                int negativeMarkNum,
                int negativeMarkDen,
                List<AiExamSection> sections,
                String officialWebsiteUrl,
                String officialSyllabusUrl,
                List<String> sourceUrls,
                @Nullable List<AiDocumentCandidate> documentCandidates,
                @Nullable List<String> availablePapers,
                @Nullable List<String> availableSubjects,
                boolean isVerified,
                boolean verifiedByLiveFetch,
                String verificationWarning,
                boolean scannedOrGarbled,
                int officialYear,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable AiExistingExamMatch existingMatch,
                boolean groundingUnavailable,
                String message,
                String modelUsed,
                String promptVersion,
                boolean cached,
                long fetchedAt,
                String syllabusOutline,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String failureReason) {
            this.officialName = officialName != null ? officialName.trim() : "";
            this.conductingBoard = conductingBoard != null ? conductingBoard.trim() : "";
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.post = post != null ? post.trim() : "";
            this.department = department != null ? department.trim() : "";
            this.level = level != null ? level.trim() : "";
            this.stage = stage != null ? stage.trim() : "";
            this.paper = paper != null ? paper.trim() : "";
            this.paperRole = paperRole != null ? paperRole.trim() : "";
            this.subject = subject != null ? subject.trim() : "";
            this.sectionLabel = sectionLabel != null ? sectionLabel.trim() : "";
            this.instructions = instructions != null ? instructions.trim() : "";
            this.syllabusPageRange = syllabusPageRange != null ? syllabusPageRange.trim() : "";
            this.isBundle = isBundle;
            this.subExams = subExams != null ? Collections.unmodifiableList(new ArrayList<>(subExams)) : Collections.emptyList();
            this.questionCount = Math.max(0, questionCount);
            this.totalMarks = totalMarks > 0.0 ? totalMarks : 0.0;
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
            this.baseTimeLimitMinutes = Math.max(0, baseTimeLimitMinutes > 0 ? baseTimeLimitMinutes : timeLimitMinutes);
            this.isUntimed = isUntimed;
            this.timeUnknown = !isUntimed && (timeUnknown || this.timeLimitMinutes <= 0);
            this.hasExplicitOmrExtraMinutes = hasExplicitOmrExtraMinutes;
            this.omrFifthOptionExtraMinutes = hasExplicitOmrExtraMinutes ? Math.max(0, Math.min(60, omrFifthOptionExtraMinutes)) : 0;
            this.totalsUnknown = totalsUnknown || (this.questionCount <= 0 || this.totalMarks <= 0.0 || (!this.isUntimed && this.timeLimitMinutes <= 0));
            String cleanMpq = marksPerQuestion != null ? marksPerQuestion.trim() : "";
            this.marksPerQuestion = cleanMpq;
            this.marksPerQuestionNum = Math.max(0, marksPerQuestionNum);
            this.marksPerQuestionDen = Math.max(1, marksPerQuestionDen);
            String cleanNeg = negativeMarkFraction != null ? negativeMarkFraction.trim() : "";
            this.negativeMarkFraction = cleanNeg;
            this.hasExplicitNegativeMark = !cleanNeg.isEmpty();
            this.negativeMarkUnknown = !this.hasExplicitNegativeMark;
            this.negativeMarkNum = Math.max(0, negativeMarkNum);
            this.negativeMarkDen = Math.max(1, negativeMarkDen);
            this.sections = sections != null ? Collections.unmodifiableList(new ArrayList<>(sections)) : Collections.emptyList();
            this.syllabusOutline = syllabusOutline != null ? syllabusOutline.trim() : "";
            this.officialWebsiteUrl = officialWebsiteUrl != null ? officialWebsiteUrl.trim() : "";
            this.officialSyllabusUrl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
            this.sourceUrls = sourceUrls != null ? Collections.unmodifiableList(new ArrayList<>(sourceUrls)) : Collections.emptyList();
            this.documentCandidates = documentCandidates != null ? Collections.unmodifiableList(new ArrayList<>(documentCandidates)) : Collections.emptyList();
            this.availablePapers = availablePapers != null ? Collections.unmodifiableList(new ArrayList<>(availablePapers)) : Collections.emptyList();
            this.availableSubjects = availableSubjects != null ? Collections.unmodifiableList(new ArrayList<>(availableSubjects)) : Collections.emptyList();
            String normVer = normalizeOfficialVerificationStatus(verificationStatus);
            this.verificationStatus = normVer;
            this.captureMethod = captureMethod != null ? captureMethod.trim() : "";
            this.failureReason = failureReason != null ? failureReason.trim() : "";
            this.isVerified = "verified_official".equals(normVer);
            this.verifiedByLiveFetch = verifiedByLiveFetch;
            this.verificationWarning = verificationWarning != null ? verificationWarning.trim() : "";
            this.scannedOrGarbled = scannedOrGarbled;
            this.officialYear = Math.max(0, officialYear);
            this.advisoryFifthOptionSuggested = advisoryFifthOptionSuggested;
            this.advisoryFifthOptionReason = advisoryFifthOptionReason != null ? advisoryFifthOptionReason.trim() : "";
            this.existingMatch = existingMatch;
            this.groundingUnavailable = groundingUnavailable;
            this.message = message != null ? message.trim() : "";
            this.modelUsed = modelUsed != null ? modelUsed.trim() : "";
            this.promptVersion = promptVersion != null ? promptVersion.trim() : "";
            this.cached = cached;
            this.fetchedAt = fetchedAt;
        }

        public boolean isNegativeMarkExplicitZero() {
            return hasExplicitNegativeMark
                    && ("0".equals(negativeMarkFraction)
                            || "0.0".equals(negativeMarkFraction)
                            || "none".equalsIgnoreCase(negativeMarkFraction));
        }

        public List<ExamSectionItem> toExamSections() {
            List<ExamSectionItem> out = new ArrayList<>();
            for (int i = 0; i < sections.size(); i++) {
                out.add(sections.get(i).toExamSectionItem(i));
            }
            return out;
        }

        public List<PresetSubExamBlueprint> toPresetSubExamBlueprints() {
            List<PresetSubExamBlueprint> out = new ArrayList<>();
            for (AiExamSubPaper sub : subExams) {
                if (sub != null && !sub.examName.isEmpty()) {
                    out.add(sub.toBlueprint());
                }
            }
            return out;
        }

        public static AiExamLookupResult fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new AiExamLookupResult("", "", "General", false, null, 0, 0.0, 0,
                        "", 0, 1, "", 0, 1, null, "", "", null,
                        false, "", false, 0, false, "", null, false, "", "", "", false, 0L);
            }
            String cat = EveAdminSystemModels.clean(o, "category", "General");
            int qs = o.isNull("questionCount") ? 0 : Math.max(0, o.optInt("questionCount", 0));
            double marks = o.isNull("totalMarks") ? 0.0 : Math.max(0.0, o.optDouble("totalMarks", 0.0));
            boolean isUntimed = !o.isNull("isUntimed") && o.optBoolean("isUntimed", false);
            int mins = o.isNull("timeLimitMinutes") ? 0 : Math.max(0, o.optInt("timeLimitMinutes", 0));
            int baseMins = o.isNull("baseTimeLimitMinutes") ? mins : Math.max(0, o.optInt("baseTimeLimitMinutes", mins));
            boolean timeUnknown = !isUntimed && (o.optBoolean("timeUnknown", false) || mins <= 0);
            boolean totalsUnknown = o.optBoolean("totalsUnknown", false) || qs <= 0 || marks <= 0.0 || (!isUntimed && mins <= 0);
            String mpq = o.isNull("marksPerQuestion")
                    ? ""
                    : EveAdminSystemModels.clean(o, "marksPerQuestion", "");
            int[] mpqFrac = mpq.isEmpty() ? new int[] { 0, 1 } : MarkingRules.parseRatio(mpq);
            int mpqNum = !mpq.isEmpty() ? o.optInt("marksPerQuestionNum", Math.max(1, mpqFrac[0])) : 0;
            int mpqDen = !mpq.isEmpty() ? o.optInt("marksPerQuestionDen", Math.max(1, mpqFrac[1])) : 1;
            String neg = (o.isNull("negativeMarkFraction") || o.optBoolean("negativeMarkUnknown", false))
                    ? ""
                    : EveAdminSystemModels.clean(o, "negativeMarkFraction", "");
            int[] negFrac = neg.isEmpty() ? new int[] { 0, 1 } : MarkingRules.parseRatio(neg);
            int negNum = !neg.isEmpty() ? o.optInt("negativeMarkNum", negFrac[0]) : 0;
            int negDen = !neg.isEmpty() ? o.optInt("negativeMarkDen", Math.max(1, negFrac[1])) : 1;
            List<AiExamSubPaper> subs = AiExamSubPaper.parseList(o.optJSONArray("subExams"), cat);
            List<AiExamSection> secs = AiExamSection.parseList(o.optJSONArray("sections"));
            List<String> srcUrls = parseCleanStringList(o.optJSONArray("sourceUrls"));
            List<AiDocumentCandidate> docCands = AiDocumentCandidate.parseList(o.optJSONArray("documentCandidates"));
            List<String> availPapers = parseCleanStringList(o.optJSONArray("availablePapers"));
            List<String> availSubjects = parseCleanStringList(o.optJSONArray("availableSubjects"));
            JSONObject adv = o.optJSONObject("advisoryFifthOption");
            boolean advSuggested = adv != null && adv.optBoolean("suggested", false);
            String advReason = adv != null ? EveAdminSystemModels.clean(adv, "reason", "") : "";
            boolean explicitExtraE = o.has("omrFifthOptionExtraMinutes")
                    && !o.isNull("omrFifthOptionExtraMinutes")
                    && !o.optBoolean("omrExtraMinutesUnknown", false);
            int extraMinE = explicitExtraE
                    ? Math.max(0, Math.min(60, o.optInt("omrFifthOptionExtraMinutes", 0)))
                    : 0;
            int year = o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0));
            String verStatus = EveAdminSystemModels.clean(o, "verificationStatus", "unverified");
            String normVerStatus = normalizeOfficialVerificationStatus(verStatus);
            String capMethod = EveAdminSystemModels.clean(o, "captureMethod", "");
            String failReason = EveAdminSystemModels.clean(o, "failureReason", "");
            boolean verifiedLive = o.optBoolean("verifiedByLiveFetch", false);
            String outline = EveAdminSystemModels.clean(o, "syllabusOutline", "");
            if (outline.isEmpty()) {
                outline = EveAdminSystemModels.clean(o, "topicsSummary", "");
            }
            if (outline.isEmpty()) {
                outline = EveAdminSystemModels.clean(o, "syllabus_outline", "");
            }
            return new AiExamLookupResult(
                    EveAdminSystemModels.clean(o, "officialName", ""),
                    EveAdminSystemModels.clean(o, "conductingBoard", ""),
                    cat,
                    EveAdminSystemModels.clean(o, "post", ""),
                    EveAdminSystemModels.clean(o, "department", ""),
                    EveAdminSystemModels.clean(o, "level", ""),
                    EveAdminSystemModels.clean(o, "stage", ""),
                    EveAdminSystemModels.clean(o, "paper", ""),
                    EveAdminSystemModels.clean(o, "paperRole", ""),
                    EveAdminSystemModels.clean(o, "subject", ""),
                    EveAdminSystemModels.clean(o, "sectionLabel", ""),
                    EveAdminSystemModels.clean(o, "instructions", ""),
                    EveAdminSystemModels.clean(o, "syllabusPageRange", ""),
                    o.optBoolean("isBundle", false) || !subs.isEmpty(),
                    subs,
                    qs, marks, mins, baseMins, isUntimed, timeUnknown, extraMinE, explicitExtraE, totalsUnknown,
                    mpq, Math.max(0, mpqNum), Math.max(1, mpqDen),
                    neg, Math.max(0, negNum), Math.max(1, negDen),
                    secs,
                    EveAdminSystemModels.clean(o, "officialWebsiteUrl", ""),
                    EveAdminSystemModels.clean(o, "officialSyllabusUrl", ""),
                    srcUrls, docCands, availPapers, availSubjects,
                    "verified_official".equals(normVerStatus),
                    verifiedLive,
                    EveAdminSystemModels.clean(o, "verificationWarning", ""),
                    o.optBoolean("scannedOrGarbled", false),
                    year,
                    advSuggested,
                    advReason,
                    AiExistingExamMatch.fromJson(o.optJSONObject("existingMatch")),
                    o.optBoolean("groundingUnavailable", false),
                    EveAdminSystemModels.clean(o, "message", ""),
                    EveAdminSystemModels.clean(o, "modelUsed", ""),
                    EveAdminSystemModels.clean(o, "promptVersion", ""),
                    o.optBoolean("cached", false),
                    o.optLong("fetchedAt", 0L),
                    outline,
                    normVerStatus,
                    capMethod,
                    failReason);
        }
    }

    @NonNull
    public static String normalizeOfficialVerificationStatus(@Nullable String raw) {
        if (raw == null) {
            return "unverified";
        }
        String lower = raw.trim().toLowerCase(Locale.US);
        if ("verified_official".equals(lower) || "verified".equals(lower)) {
            return "verified_official";
        }
        if ("admin_uploaded".equals(lower)) {
            return "admin_uploaded";
        }
        return "unverified";
    }

    /** S2C R7: Canonical paper/subject identity forwarded across JSON, binary, multipart, and cache keys. */
    public static final class SyllabusIdentityRequest {
        public final String boardName;
        public final String department;
        public final String post;
        public final String level;
        public final String stage;
        public final String paper;
        public final String paperRole;
        public final String subject;
        public final String sectionLabel;
        public final int officialYear;
        public final String syllabusPageRange;
        public final boolean forceRefresh;
        public final String examId;

        public SyllabusIdentityRequest(
                @Nullable String boardName,
                @Nullable String department,
                @Nullable String post,
                @Nullable String level,
                @Nullable String stage,
                @Nullable String paper,
                @Nullable String paperRole,
                @Nullable String subject,
                @Nullable String sectionLabel,
                int officialYear,
                @Nullable String syllabusPageRange,
                boolean forceRefresh) {
            this(boardName, department, post, level, stage, paper, paperRole, subject,
                    sectionLabel, officialYear, syllabusPageRange, forceRefresh, "");
        }

        public SyllabusIdentityRequest(
                @Nullable String boardName,
                @Nullable String department,
                @Nullable String post,
                @Nullable String level,
                @Nullable String stage,
                @Nullable String paper,
                @Nullable String paperRole,
                @Nullable String subject,
                @Nullable String sectionLabel,
                int officialYear,
                @Nullable String syllabusPageRange,
                boolean forceRefresh,
                @Nullable String examId) {
            this.boardName = boardName != null ? boardName.trim() : "";
            this.department = department != null ? department.trim() : "";
            this.post = post != null ? post.trim() : "";
            this.level = level != null ? level.trim() : "";
            this.stage = stage != null ? stage.trim() : "";
            this.paper = paper != null ? paper.trim() : "";
            this.paperRole = paperRole != null ? paperRole.trim() : "";
            this.subject = subject != null ? subject.trim() : "";
            this.sectionLabel = sectionLabel != null ? sectionLabel.trim() : "";
            this.officialYear = (officialYear >= 1990 && officialYear <= 2100) ? officialYear : 0;
            this.syllabusPageRange = syllabusPageRange != null ? syllabusPageRange.trim() : "";
            this.forceRefresh = forceRefresh;
            this.examId = examId != null ? examId.trim() : "";
        }

        @NonNull
        public SyllabusIdentityRequest withExamId(@Nullable String newExamId) {
            return new SyllabusIdentityRequest(boardName, department, post, level, stage, paper,
                    paperRole, subject, sectionLabel, officialYear, syllabusPageRange, forceRefresh, newExamId);
        }

        /** Identity-aware in-flight and reuse key (replaces unsafe URL-only deduplication). */
        @NonNull
        public String buildRequestKey(@Nullable String examName, @Nullable String primaryUrl) {
            String namePart = examName != null ? examName.trim().toLowerCase(Locale.US) : "";
            String urlPart = primaryUrl != null ? primaryUrl.trim() : "";
            return namePart
                    + "|b=" + boardName.toLowerCase(Locale.US)
                    + "|d=" + department.toLowerCase(Locale.US)
                    + "|po=" + post.toLowerCase(Locale.US)
                    + "|lv=" + level.toLowerCase(Locale.US)
                    + "|st=" + stage.toLowerCase(Locale.US)
                    + "|p=" + paper.toLowerCase(Locale.US)
                    + "|r=" + paperRole.toLowerCase(Locale.US)
                    + "|s=" + subject.toLowerCase(Locale.US)
                    + "|sec=" + sectionLabel.toLowerCase(Locale.US)
                    + "|y=" + officialYear
                    + "|pg=" + syllabusPageRange.toLowerCase(Locale.US)
                    + "|u=" + urlPart;
        }

        @NonNull
        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                if (!boardName.isEmpty()) obj.put("boardName", boardName);
                if (!department.isEmpty()) obj.put("department", department);
                if (!post.isEmpty()) obj.put("post", post);
                if (!level.isEmpty()) obj.put("level", level);
                if (!stage.isEmpty()) obj.put("stage", stage);
                if (!paper.isEmpty()) obj.put("paper", paper);
                if (!paperRole.isEmpty()) obj.put("paperRole", paperRole);
                if (!subject.isEmpty()) obj.put("subject", subject);
                if (!sectionLabel.isEmpty()) obj.put("sectionLabel", sectionLabel);
                if (officialYear >= 1990) obj.put("officialYear", officialYear);
                if (!syllabusPageRange.isEmpty()) obj.put("syllabusPageRange", syllabusPageRange);
            } catch (Exception ignored) {
            }
            return obj;
        }

        @NonNull
        public static SyllabusIdentityRequest fromJson(@Nullable JSONObject obj) {
            if (obj == null) {
                return new SyllabusIdentityRequest("", "", "", "", "", "", "", "", "", 0, "", false);
            }
            return new SyllabusIdentityRequest(
                    EveAdminSystemModels.clean(obj, "boardName", ""),
                    EveAdminSystemModels.clean(obj, "department", ""),
                    EveAdminSystemModels.clean(obj, "post", ""),
                    EveAdminSystemModels.clean(obj, "level", ""),
                    EveAdminSystemModels.clean(obj, "stage", ""),
                    EveAdminSystemModels.clean(obj, "paper", ""),
                    EveAdminSystemModels.clean(obj, "paperRole", ""),
                    EveAdminSystemModels.clean(obj, "subject", ""),
                    EveAdminSystemModels.clean(obj, "sectionLabel", ""),
                    obj.optInt("officialYear", 0),
                    EveAdminSystemModels.clean(obj, "syllabusPageRange", ""),
                    false);
        }
    }

    /** S2C R8: Server-authoritative official syllabus metadata returned by GET/POST/PUT /api/exams. */
    public static final class OfficialSyllabusMeta {
        public final String documentId;
        public final String linkId;
        public final String sha256;
        public final String boardName;
        public final String department;
        public final String post;
        public final String subject;
        public final String paper;
        public final String paperRole;
        public final String stage;
        public final String level;
        public final String sectionLabel;
        public final int officialYear;
        public final String syllabusPageRange;
        public final String sourceUrl;
        public final String fileName;
        public final String captureMethod;
        public final String verificationStatus;
        public final boolean officialVerified;
        public final boolean revoked;
        public final long revokedAt;
        public final String revokeReason;
        public final boolean isLatest;
        public final String sourceMirrorHost;
        public final String blueprintStatus;
        public final String historicalPatternStatus;

        public OfficialSyllabusMeta(
                String documentId,
                String linkId,
                String sha256,
                String boardName,
                String department,
                String subject,
                String paper,
                String paperRole,
                String stage,
                String level,
                String sectionLabel,
                int officialYear,
                String syllabusPageRange,
                String sourceUrl,
                String fileName,
                String captureMethod,
                String verificationStatus,
                boolean officialVerified,
                boolean revoked,
                long revokedAt,
                String revokeReason,
                boolean isLatest) {
            this(documentId, linkId, sha256, boardName, department, "", subject, paper, paperRole,
                    stage, level, sectionLabel, officialYear, syllabusPageRange, sourceUrl, fileName,
                    captureMethod, verificationStatus, officialVerified, revoked, revokedAt, revokeReason,
                    isLatest, "", "", "");
        }

        public OfficialSyllabusMeta(
                String documentId,
                String linkId,
                String sha256,
                String boardName,
                String department,
                String post,
                String subject,
                String paper,
                String paperRole,
                String stage,
                String level,
                String sectionLabel,
                int officialYear,
                String syllabusPageRange,
                String sourceUrl,
                String fileName,
                String captureMethod,
                String verificationStatus,
                boolean officialVerified,
                boolean revoked,
                long revokedAt,
                String revokeReason,
                boolean isLatest,
                String sourceMirrorHost,
                String blueprintStatus,
                String historicalPatternStatus) {
            this.documentId = documentId != null ? documentId.trim() : "";
            this.linkId = linkId != null ? linkId.trim() : "";
            this.sha256 = sha256 != null ? sha256.trim() : "";
            this.boardName = boardName != null ? boardName.trim() : "";
            this.department = department != null ? department.trim() : "";
            this.post = post != null ? post.trim() : "";
            this.subject = subject != null ? subject.trim() : "";
            this.paper = paper != null ? paper.trim() : "";
            this.paperRole = paperRole != null ? paperRole.trim() : "";
            this.stage = stage != null ? stage.trim() : "";
            this.level = level != null ? level.trim() : "";
            this.sectionLabel = sectionLabel != null ? sectionLabel.trim() : "";
            this.officialYear = officialYear >= 1990 ? officialYear : 0;
            this.syllabusPageRange = syllabusPageRange != null ? syllabusPageRange.trim() : "";
            this.sourceUrl = sourceUrl != null ? sourceUrl.trim() : "";
            this.fileName = fileName != null ? fileName.trim() : "";
            this.captureMethod = captureMethod != null ? captureMethod.trim() : "";
            this.sourceMirrorHost = sourceMirrorHost != null ? sourceMirrorHost.trim().toLowerCase(Locale.US) : "";
            this.blueprintStatus = blueprintStatus != null ? blueprintStatus.trim().toLowerCase(Locale.US) : "";
            this.historicalPatternStatus = historicalPatternStatus != null ? historicalPatternStatus.trim().toLowerCase(Locale.US) : "";
            String normVer = normalizeOfficialVerificationStatus(verificationStatus);
            this.verificationStatus = revoked ? "unverified" : normVer;
            this.revoked = revoked;
            this.revokedAt = Math.max(0L, revokedAt);
            this.revokeReason = revokeReason != null ? revokeReason.trim() : "";
            this.isLatest = isLatest;
            this.officialVerified = !revoked && isLatest && officialVerified
                    && this.sourceMirrorHost.isEmpty()
                    && "verified_official".equals(this.verificationStatus)
                    && "worker_fetch".equals(this.captureMethod);
        }

        @Nullable
        public static OfficialSyllabusMeta fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            String docId = EveAdminSystemModels.clean(o, "documentId", "");
            if (docId.isEmpty()) return null;
            return new OfficialSyllabusMeta(
                    docId,
                    EveAdminSystemModels.clean(o, "linkId", ""),
                    EveAdminSystemModels.clean(o, "sha256", ""),
                    EveAdminSystemModels.clean(o, "boardName", ""),
                    EveAdminSystemModels.clean(o, "department", ""),
                    EveAdminSystemModels.clean(o, "post", ""),
                    EveAdminSystemModels.clean(o, "subject", ""),
                    EveAdminSystemModels.clean(o, "paper", ""),
                    EveAdminSystemModels.clean(o, "paperRole", ""),
                    EveAdminSystemModels.clean(o, "stage", ""),
                    EveAdminSystemModels.clean(o, "level", ""),
                    EveAdminSystemModels.clean(o, "sectionLabel", ""),
                    o.isNull("officialYear") ? 0 : o.optInt("officialYear", 0),
                    EveAdminSystemModels.clean(o, "syllabusPageRange", ""),
                    EveAdminSystemModels.clean(o, "sourceUrl", ""),
                    EveAdminSystemModels.clean(o, "fileName", ""),
                    EveAdminSystemModels.clean(o, "captureMethod", ""),
                    EveAdminSystemModels.clean(o, "verificationStatus", "unverified"),
                    o.optBoolean("officialVerified", false),
                    o.optBoolean("revoked", false),
                    o.isNull("revokedAt") ? 0L : o.optLong("revokedAt", 0L),
                    EveAdminSystemModels.clean(o, "revokeReason", ""),
                    o.optBoolean("isLatest", true),
                    EveAdminSystemModels.clean(o, "sourceMirrorHost", ""),
                    EveAdminSystemModels.clean(o, "blueprintStatus", ""),
                    EveAdminSystemModels.clean(o, "historicalPatternStatus", ""));
        }
    }

    /** R1: Deterministic section row extracted from an official syllabus PDF. */
    public static final class ExtractedCredentialSection {
        public final String name;
        public final int questionCount;
        public final double marks;
        public final int pageNumber;

        public ExtractedCredentialSection(@Nullable String name, int questionCount, double marks, int pageNumber) {
            this.name = name != null ? name.trim() : "";
            this.questionCount = Math.max(0, questionCount);
            this.marks = marks > 0.0 ? marks : 0.0;
            this.pageNumber = Math.max(0, pageNumber);
        }

        public static List<ExtractedCredentialSection> parseList(@Nullable JSONArray arr) {
            if (arr == null || arr.length() == 0) return Collections.emptyList();
            List<ExtractedCredentialSection> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = EveAdminSystemModels.clean(o, "name", "");
                int qs = o.isNull("questionCount") ? 0 : Math.max(0, o.optInt("questionCount", 0));
                double marks = o.isNull("marks") ? 0.0 : o.optDouble("marks", 0.0);
                if (Double.isNaN(marks) || Double.isInfinite(marks) || marks < 0.0) marks = 0.0;
                int pg = Math.max(0, o.optInt("pageNumber", 0));
                if (!name.isEmpty() || qs > 0 || marks > 0.0) {
                    out.add(new ExtractedCredentialSection(name, qs, marks, pg));
                }
            }
            return Collections.unmodifiableList(out);
        }

        public ExamSectionItem toExamSectionItem(int index) {
            int mpqNum = 0;
            int mpqDen = 1;
            if (questionCount > 0 && marks > 0.0) {
                int[] red = MarkingRules.reduceFraction((int) Math.round(marks * 100.0), questionCount * 100);
                mpqNum = red[0];
                mpqDen = red[1];
            }
            return new ExamSectionItem(
                    "pdf_sec_" + (index + 1),
                    name.isEmpty() ? ("Section " + (index + 1)) : name,
                    questionCount,
                    mpqNum,
                    mpqDen,
                    0);
        }
    }

    /** R1: Non-written stage total excluded from written examination credentials (e.g. PET/PST/eligibility). */
    public static final class ExcludedStageTotal {
        public final String label;
        public final double marks;
        public final int pageNumber;

        public ExcludedStageTotal(@Nullable String label, double marks, int pageNumber) {
            this.label = label != null ? label.trim() : "";
            this.marks = marks > 0.0 ? marks : 0.0;
            this.pageNumber = Math.max(0, pageNumber);
        }

        public static List<ExcludedStageTotal> parseList(@Nullable JSONArray arr) {
            if (arr == null || arr.length() == 0) return Collections.emptyList();
            List<ExcludedStageTotal> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String label = EveAdminSystemModels.clean(o, "label", "");
                double marks = o.optDouble("marks", 0.0);
                if (Double.isNaN(marks) || Double.isInfinite(marks) || marks <= 0.0) continue;
                int pg = Math.max(0, o.optInt("pageNumber", 0));
                out.add(new ExcludedStageTotal(label, marks, pg));
            }
            return Collections.unmodifiableList(out);
        }
    }

    /** R1: Typed deterministic credentials extracted from an attached official syllabus PDF. */
    public static final class ExtractedWrittenCredentials {
        public final int questionCount;
        public final double writtenMarks;
        public final int timeLimitMinutes;
        public final String negativeMarkFraction;
        public final boolean hasNegativeMark;
        public final List<ExtractedCredentialSection> sections;
        public final List<ExcludedStageTotal> excludedStageTotals;
        public final List<Integer> sourcePages;
        public final String factSource;
        public final String confidence;
        public final boolean reviewRequired;
        public final List<String> warnings;

        public ExtractedWrittenCredentials(
                int questionCount,
                double writtenMarks,
                int timeLimitMinutes,
                @Nullable String negativeMarkFraction,
                @Nullable List<ExtractedCredentialSection> sections,
                @Nullable List<ExcludedStageTotal> excludedStageTotals,
                @Nullable List<Integer> sourcePages,
                @Nullable String factSource,
                @Nullable String confidence,
                boolean reviewRequired,
                @Nullable List<String> warnings) {
            this.questionCount = Math.max(0, questionCount);
            this.writtenMarks = (!Double.isNaN(writtenMarks) && !Double.isInfinite(writtenMarks) && writtenMarks > 0.0)
                    ? writtenMarks : 0.0;
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
            String cleanNeg = negativeMarkFraction != null ? negativeMarkFraction.trim() : "";
            this.negativeMarkFraction = cleanNeg;
            this.hasNegativeMark = !cleanNeg.isEmpty();
            this.sections = sections != null
                    ? Collections.unmodifiableList(new ArrayList<>(sections))
                    : Collections.emptyList();
            this.excludedStageTotals = excludedStageTotals != null
                    ? Collections.unmodifiableList(new ArrayList<>(excludedStageTotals))
                    : Collections.emptyList();
            this.sourcePages = sourcePages != null
                    ? Collections.unmodifiableList(new ArrayList<>(sourcePages))
                    : Collections.emptyList();
            this.factSource = factSource != null && !factSource.trim().isEmpty() ? factSource.trim() : "pdf_extracted";
            this.confidence = confidence != null && !confidence.trim().isEmpty() ? confidence.trim() : "none";
            this.reviewRequired = reviewRequired;
            this.warnings = warnings != null
                    ? Collections.unmodifiableList(new ArrayList<>(warnings))
                    : Collections.emptyList();
        }

        public boolean hasAnyCredentialValue() {
            return questionCount > 0 || writtenMarks > 0.0 || timeLimitMinutes > 0
                    || hasNegativeMark || !sections.isEmpty();
        }

        public boolean isHighConfidence() {
            return "high".equalsIgnoreCase(confidence) && !reviewRequired;
        }

        @Nullable
        public static ExtractedWrittenCredentials fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            int qs = o.isNull("questionCount") ? 0 : Math.max(0, o.optInt("questionCount", 0));
            double marks = o.isNull("writtenMarks") ? 0.0 : o.optDouble("writtenMarks", 0.0);
            if (Double.isNaN(marks) || Double.isInfinite(marks) || marks < 0.0) marks = 0.0;
            int mins = o.isNull("timeLimitMinutes") ? 0 : Math.max(0, o.optInt("timeLimitMinutes", 0));
            String neg = o.isNull("negativeMarkFraction")
                    ? ""
                    : EveAdminSystemModels.clean(o, "negativeMarkFraction", "");
            List<ExtractedCredentialSection> secs = ExtractedCredentialSection.parseList(o.optJSONArray("sections"));
            List<ExcludedStageTotal> excl = ExcludedStageTotal.parseList(o.optJSONArray("excludedStageTotals"));
            List<Integer> pages = new ArrayList<>();
            JSONArray pArr = o.optJSONArray("sourcePages");
            if (pArr != null) {
                for (int i = 0; i < pArr.length(); i++) {
                    int pg = pArr.optInt(i, 0);
                    if (pg > 0 && !pages.contains(pg)) pages.add(pg);
                }
            }
            String factSource = EveAdminSystemModels.clean(o, "factSource", "pdf_extracted");
            String confidence = EveAdminSystemModels.clean(o, "confidence", "none");
            boolean reviewRequired = o.optBoolean("reviewRequired", false);
            List<String> warnings = new ArrayList<>();
            JSONArray wArr = o.optJSONArray("warnings");
            if (wArr != null) {
                for (int i = 0; i < wArr.length(); i++) {
                    String w = wArr.optString(i, "").trim();
                    if (!w.isEmpty() && !warnings.contains(w)) warnings.add(w);
                }
            }
            return new ExtractedWrittenCredentials(
                    qs, marks, mins, neg, secs, excl, pages, factSource, confidence, reviewRequired, warnings);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                if (questionCount > 0) o.put("questionCount", questionCount);
                else o.put("questionCount", JSONObject.NULL);
                if (writtenMarks > 0.0) o.put("writtenMarks", writtenMarks);
                else o.put("writtenMarks", JSONObject.NULL);
                if (timeLimitMinutes > 0) o.put("timeLimitMinutes", timeLimitMinutes);
                else o.put("timeLimitMinutes", JSONObject.NULL);
                if (hasNegativeMark) o.put("negativeMarkFraction", negativeMarkFraction);
                else o.put("negativeMarkFraction", JSONObject.NULL);
                JSONArray secArr = new JSONArray();
                for (ExtractedCredentialSection s : sections) {
                    JSONObject so = new JSONObject();
                    so.put("name", s.name);
                    so.put("questionCount", s.questionCount);
                    so.put("marks", s.marks);
                    so.put("pageNumber", s.pageNumber);
                    secArr.put(so);
                }
                o.put("sections", secArr);
                JSONArray exArr = new JSONArray();
                for (ExcludedStageTotal ex : excludedStageTotals) {
                    JSONObject eo = new JSONObject();
                    eo.put("label", ex.label);
                    eo.put("marks", ex.marks);
                    eo.put("pageNumber", ex.pageNumber);
                    exArr.put(eo);
                }
                o.put("excludedStageTotals", exArr);
                JSONArray pgArr = new JSONArray();
                for (Integer pg : sourcePages) pgArr.put(pg);
                o.put("sourcePages", pgArr);
                o.put("factSource", factSource);
                o.put("confidence", confidence);
                o.put("reviewRequired", reviewRequired);
                JSONArray wArr = new JSONArray();
                for (String w : warnings) wArr.put(w);
                o.put("warnings", wArr);
            } catch (JSONException ignored) {
            }
            return o;
        }
    }

    /** Pack 10A/18.1/20A/20B/S2C: Result of POST /api/admin/ai/syllabus-stage (pre-create PDF staging). */
    public static final class StagedSyllabusResult {
        public final boolean staged;
        public final String discoveryStatus;
        public final String documentId;
        public final String syllabusUrl;
        public final String syllabusFileName;
        public final String officialSyllabusUrl;
        public final long sizeBytes;
        public final String sha256;
        public final String reason;
        public final String verificationStatus;
        public final String captureMethod;
        public final String syllabusPageRange;
        public final String boardName;
        public final int officialYear;
        public final String sourceUrl;
        public final String failureReason;
        public final boolean reusedFromVault;
        public final String docType;
        public final String page1Heading;
        public final String gateDecision;
        public final String gateRejectReason;
        public final String mirrorSourceUrl;
        public final String sourceMirrorHost;
        public final String post;
        public final String level;
        public final String subject;
        public final String paper;
        public final String department;
        public final String stage;
        public final String paperRole;
        public final String sectionLabel;
        public final String adapterId;
        public final String recommendedPortalUrl;
        public final List<String> availableSubjects;
        public final List<String> availablePapers;
        private boolean pendingReview;
        public boolean isPendingReview() { return pendingReview; }
        private boolean readabilityReviewOnly;
        public boolean isReadabilityReviewOnly() { return readabilityReviewOnly; }
        private String reviewToken = "";
        public String getReviewToken() { return reviewToken; }
        private String reviewOpId = "";
        public String getReviewOpId() { return reviewOpId; }
        private String sourceHost = "";
        public String getSourceHost() { return sourceHost; }
        private String sourceKind = "";
        public String getSourceKind() { return sourceKind; }
        private boolean officialVerified;
        public boolean isOfficialVerified() { return officialVerified; }
        private String syllabusOutline = "";
        public String getSyllabusOutline() { return syllabusOutline; }
        private String syllabusOutlineStatus = "unavailable";
        public String getSyllabusOutlineStatus() { return syllabusOutlineStatus; }
        private String syllabusOutlinePages = "";
        public String getSyllabusOutlinePages() { return syllabusOutlinePages; }
        public static final class RecoveryCandidate {
            public final String candidateId;
            public final String url;
            public final String title;
            public final String host;
            public final boolean isDirectPdfHint;
            public final String sourceListingUrl;
            public final String scopeLabel;
            public final String transportOutcome;

            public RecoveryCandidate(
                    @Nullable String candidateId,
                    @Nullable String url,
                    @Nullable String title,
                    @Nullable String host,
                    boolean isDirectPdfHint,
                    @Nullable String sourceListingUrl,
                    @Nullable String scopeLabel,
                    @Nullable String transportOutcome) {
                this.candidateId = candidateId != null ? candidateId.trim() : "";
                this.url = url != null ? url.trim() : "";
                this.title = title != null ? title.trim() : "";
                this.host = host != null ? host.trim().toLowerCase(Locale.US) : "";
                this.isDirectPdfHint = isDirectPdfHint;
                this.sourceListingUrl = sourceListingUrl != null ? sourceListingUrl.trim() : "";
                this.scopeLabel = scopeLabel != null ? scopeLabel.trim() : "";
                this.transportOutcome = transportOutcome != null ? transportOutcome.trim() : "";
            }

            @Nullable
            public static RecoveryCandidate fromJson(@Nullable JSONObject o) {
                if (o == null) return null;
                String url = EveAdminSystemModels.clean(o, "url", "");
                if (url.isEmpty() || !url.startsWith("https://")) return null;
                String candId = EveAdminSystemModels.clean(o, "candidateId", "");
                String host = EveAdminSystemModels.clean(o, "host", "");
                String title = EveAdminSystemModels.clean(o, "title", host);
                return new RecoveryCandidate(
                        candId,
                        url,
                        title,
                        host,
                        o.optBoolean("isDirectPdfHint", false),
                        EveAdminSystemModels.clean(o, "sourceListingUrl", ""),
                        EveAdminSystemModels.clean(o, "scopeLabel", ""),
                        EveAdminSystemModels.clean(o, "transportOutcome", ""));
            }
        }

        private List<String> deviceFetchUrls = Collections.emptyList();
        private List<RecoveryCandidate> recoveryCandidates = Collections.emptyList();
        private boolean hostRecoveryUsed;
        public List<String> getDeviceFetchUrls() { return deviceFetchUrls; }
        public List<RecoveryCandidate> getRecoveryCandidates() { return recoveryCandidates; }
        public boolean isHostRecoveryUsed() { return hostRecoveryUsed; }
        private List<String> availableExams = Collections.emptyList();
        public List<String> getAvailableExams() { return availableExams; }
        private String examIdentityStatus = "unavailable";
        private String documentStatus = "unavailable";
        private String metadataStatus = "unavailable";
        private String actionableState = "";
        private boolean officialSearchUsed;
        private boolean officialSearchCached;
        private String officialSearchStatus = "";
        public String getExamIdentityStatus() { return examIdentityStatus; }
        public String getDocumentStatus() { return documentStatus; }
        public String getMetadataStatus() { return metadataStatus; }
        public String getActionableState() { return actionableState; }
        public boolean isOfficialSearchUsed() { return officialSearchUsed; }
        public boolean isOfficialSearchCached() { return officialSearchCached; }
        public String getOfficialSearchStatus() { return officialSearchStatus; }
        @Nullable public final ExtractedWrittenCredentials extractedCredentials;

        public StagedSyllabusResult(
                boolean staged,
                @Nullable String syllabusUrl,
                @Nullable String syllabusFileName,
                @Nullable String officialSyllabusUrl,
                long sizeBytes,
                @Nullable String sha256,
                @Nullable String reason) {
            this(staged, syllabusUrl, syllabusFileName, officialSyllabusUrl, sizeBytes, sha256, reason,
                    "unverified", "", "", "", 0, officialSyllabusUrl, "", false,
                    "", "", "", "", "", "");
        }

        public StagedSyllabusResult(
                boolean staged,
                @Nullable String syllabusUrl,
                @Nullable String syllabusFileName,
                @Nullable String officialSyllabusUrl,
                long sizeBytes,
                @Nullable String sha256,
                @Nullable String reason,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String syllabusPageRange,
                @Nullable String boardName,
                int officialYear,
                @Nullable String sourceUrl,
                @Nullable String failureReason,
                boolean reusedFromVault) {
            this(staged, syllabusUrl, syllabusFileName, officialSyllabusUrl, sizeBytes, sha256, reason,
                    verificationStatus, captureMethod, syllabusPageRange, boardName, officialYear,
                    sourceUrl, failureReason, reusedFromVault, "", "", "", "", "", "");
        }

        public StagedSyllabusResult(
                boolean staged,
                @Nullable String syllabusUrl,
                @Nullable String syllabusFileName,
                @Nullable String officialSyllabusUrl,
                long sizeBytes,
                @Nullable String sha256,
                @Nullable String reason,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String syllabusPageRange,
                @Nullable String boardName,
                int officialYear,
                @Nullable String sourceUrl,
                @Nullable String failureReason,
                boolean reusedFromVault,
                @Nullable String docType,
                @Nullable String page1Heading,
                @Nullable String gateDecision,
                @Nullable String gateRejectReason,
                @Nullable String mirrorSourceUrl,
                @Nullable String sourceMirrorHost) {
            this(staged, syllabusUrl, syllabusFileName, officialSyllabusUrl, sizeBytes, sha256, reason,
                    verificationStatus, captureMethod, syllabusPageRange, boardName, officialYear,
                    sourceUrl, failureReason, reusedFromVault, docType, page1Heading, gateDecision,
                    gateRejectReason, mirrorSourceUrl, sourceMirrorHost,
                    "", "", "", "", "", "", "", "", "", "", null, null);
        }

        public StagedSyllabusResult(
                boolean staged,
                @Nullable String syllabusUrl,
                @Nullable String syllabusFileName,
                @Nullable String officialSyllabusUrl,
                long sizeBytes,
                @Nullable String sha256,
                @Nullable String reason,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String syllabusPageRange,
                @Nullable String boardName,
                int officialYear,
                @Nullable String sourceUrl,
                @Nullable String failureReason,
                boolean reusedFromVault,
                @Nullable String docType,
                @Nullable String page1Heading,
                @Nullable String gateDecision,
                @Nullable String gateRejectReason,
                @Nullable String mirrorSourceUrl,
                @Nullable String sourceMirrorHost,
                @Nullable String discoveryStatus,
                @Nullable String documentId,
                @Nullable String subject,
                @Nullable String paper,
                @Nullable String department,
                @Nullable String stage,
                @Nullable String paperRole,
                @Nullable String sectionLabel,
                @Nullable String adapterId,
                @Nullable String recommendedPortalUrl,
                @Nullable List<String> availableSubjects,
                @Nullable List<String> availablePapers) {
            this(staged, syllabusUrl, syllabusFileName, officialSyllabusUrl, sizeBytes, sha256, reason,
                    verificationStatus, captureMethod, syllabusPageRange, boardName, officialYear,
                    sourceUrl, failureReason, reusedFromVault, docType, page1Heading, gateDecision,
                    gateRejectReason, mirrorSourceUrl, sourceMirrorHost, discoveryStatus, documentId,
                    "", "", subject, paper, department, stage, paperRole, sectionLabel,
                    adapterId, recommendedPortalUrl, availableSubjects, availablePapers, null);
        }

        public StagedSyllabusResult(
                boolean staged,
                @Nullable String syllabusUrl,
                @Nullable String syllabusFileName,
                @Nullable String officialSyllabusUrl,
                long sizeBytes,
                @Nullable String sha256,
                @Nullable String reason,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String syllabusPageRange,
                @Nullable String boardName,
                int officialYear,
                @Nullable String sourceUrl,
                @Nullable String failureReason,
                boolean reusedFromVault,
                @Nullable String docType,
                @Nullable String page1Heading,
                @Nullable String gateDecision,
                @Nullable String gateRejectReason,
                @Nullable String mirrorSourceUrl,
                @Nullable String sourceMirrorHost,
                @Nullable String discoveryStatus,
                @Nullable String documentId,
                @Nullable String post,
                @Nullable String level,
                @Nullable String subject,
                @Nullable String paper,
                @Nullable String department,
                @Nullable String stage,
                @Nullable String paperRole,
                @Nullable String sectionLabel,
                @Nullable String adapterId,
                @Nullable String recommendedPortalUrl,
                @Nullable List<String> availableSubjects,
                @Nullable List<String> availablePapers,
                @Nullable ExtractedWrittenCredentials extractedCredentials) {
            this.staged = staged;
            this.syllabusUrl = syllabusUrl != null ? syllabusUrl.trim() : "";
            this.syllabusFileName = syllabusFileName != null ? syllabusFileName.trim() : "";
            this.officialSyllabusUrl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.sha256 = sha256 != null ? sha256.trim() : "";
            this.reason = reason != null ? reason.trim() : "";
            this.verificationStatus = normalizeOfficialVerificationStatus(verificationStatus);
            this.captureMethod = captureMethod != null ? captureMethod.trim() : "";
            this.syllabusPageRange = syllabusPageRange != null ? syllabusPageRange.trim() : "";
            this.boardName = boardName != null ? boardName.trim() : "";
            this.officialYear = Math.max(0, officialYear);
            this.sourceUrl = sourceUrl != null ? sourceUrl.trim() : "";
            this.failureReason = failureReason != null ? failureReason.trim() : "";
            this.reusedFromVault = reusedFromVault;
            this.docType = docType != null ? docType.trim() : "";
            this.page1Heading = page1Heading != null ? page1Heading.trim() : "";
            this.gateDecision = gateDecision != null ? gateDecision.trim() : "";
            this.gateRejectReason = gateRejectReason != null ? gateRejectReason.trim() : "";
            this.mirrorSourceUrl = mirrorSourceUrl != null ? mirrorSourceUrl.trim() : "";
            this.sourceMirrorHost = sourceMirrorHost != null ? sourceMirrorHost.trim() : "";
            this.discoveryStatus = normalizeDiscoveryStatus(
                    this.staged, discoveryStatus, this.verificationStatus, this.captureMethod,
                    this.mirrorSourceUrl, this.sourceMirrorHost, this.gateDecision, this.failureReason);
            this.documentId = documentId != null ? documentId.trim() : "";
            this.post = post != null ? post.trim() : "";
            this.level = level != null ? level.trim() : "";
            this.subject = subject != null ? subject.trim() : "";
            this.paper = paper != null ? paper.trim() : "";
            this.department = department != null ? department.trim() : "";
            this.stage = stage != null ? stage.trim() : "";
            this.paperRole = paperRole != null ? paperRole.trim() : "";
            this.sectionLabel = sectionLabel != null ? sectionLabel.trim() : "";
            this.adapterId = adapterId != null ? adapterId.trim() : "";
            this.recommendedPortalUrl = recommendedPortalUrl != null ? recommendedPortalUrl.trim() : "";
            this.availableSubjects = availableSubjects != null
                    ? Collections.unmodifiableList(new ArrayList<>(availableSubjects))
                    : Collections.emptyList();
            this.availablePapers = availablePapers != null
                    ? Collections.unmodifiableList(new ArrayList<>(availablePapers))
                    : Collections.emptyList();
            this.extractedCredentials = extractedCredentials;
        }

        /** S2C R1/R9: Green official badge requires authoritative verified server fetch with zero mirror provenance. */
        public static boolean isAuthoritativelyVerified(
                boolean staged,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String mirrorSourceUrl,
                @Nullable String sourceMirrorHost) {
            return staged
                    && "verified_official".equals(normalizeOfficialVerificationStatus(verificationStatus))
                    && "worker_fetch".equals(captureMethod != null ? captureMethod.trim() : "")
                    && (mirrorSourceUrl == null || mirrorSourceUrl.trim().isEmpty())
                    && (sourceMirrorHost == null || sourceMirrorHost.trim().isEmpty());
        }

        public boolean isAuthoritativelyVerified() {
            return isAuthoritativelyVerified(staged, verificationStatus, captureMethod, mirrorSourceUrl, sourceMirrorHost);
        }

        @NonNull
        public static String normalizeDiscoveryStatus(
                boolean staged,
                @Nullable String rawStatus,
                @Nullable String verificationStatus,
                @Nullable String captureMethod,
                @Nullable String mirrorSourceUrl,
                @Nullable String sourceMirrorHost,
                @Nullable String gateDecision,
                @Nullable String failureReason) {
            if (staged) {
                return isAuthoritativelyVerified(staged, verificationStatus, captureMethod, mirrorSourceUrl, sourceMirrorHost)
                        ? "verified_document"
                        : "unverified_manual_attachment";
            }
            String clean = rawStatus != null ? rawStatus.trim().toLowerCase(Locale.US) : "";
            if ("paper_selection_required".equals(clean)
                    || "subject_selection_required".equals(clean)
                    || "multiple_exams_found".equals(clean)
                    || "official_document_unavailable".equals(clean)
                    || "latest_edition_unestablished".equals(clean)
                    || "portal_temporarily_inaccessible".equals(clean)
                    || "device_capture_required".equals(clean)
                    || "review_required".equals(clean)
                    || "invalid_or_mismatched_document".equals(clean)
                    || "retryable_provider_failure".equals(clean)) {
                return clean;
            }
            String dec = gateDecision != null ? gateDecision.trim().toUpperCase(Locale.US) : "";
            String fail = failureReason != null ? failureReason.trim().toLowerCase(Locale.US) : "";
            if ("NEEDS_PAPER".equals(dec) || "needs_paper".equals(fail)) {
                return "paper_selection_required";
            }
            if ("NEEDS_SUBJECT".equals(dec) || "needs_subject".equals(fail)) {
                return "subject_selection_required";
            }
            if ("budget_exhausted".equals(fail)) {
                return "retryable_provider_failure";
            }
            if ("http_403_waf".equals(fail)) {
                return "device_capture_required";
            }
            if ("timeout".equals(fail) || "http_5xx".equals(fail) || "network_error".equals(fail) || "ssl_error".equals(fail)) {
                return "portal_temporarily_inaccessible";
            }
            if ("doc_gate_rejected".equals(fail) || "invalid_pdf_magic".equals(fail) || "too_large".equals(fail) || "REJECT".equals(dec)) {
                return "invalid_or_mismatched_document";
            }
            return "official_document_unavailable";
        }

        private static List<String> parseStringList(@Nullable JSONArray arr) {
            if (arr == null || arr.length() == 0) {
                return Collections.emptyList();
            }
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                String v = arr.optString(i, "").trim();
                if (!v.isEmpty() && !out.contains(v)) {
                    out.add(v);
                }
            }
            return out;
        }

        public static StagedSyllabusResult fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new StagedSyllabusResult(false, "", "", "", 0L, "", "No staging response.");
            }
            int year = o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0));
            String reason = EveAdminSystemModels.clean(o, "reason", "");
            String failReason = EveAdminSystemModels.clean(o, "failureReason", "");
            String gateDecision = EveAdminSystemModels.clean(o, "gateDecision", "");
            String docType = EveAdminSystemModels.clean(o, "docType", "");
            if (docType.isEmpty()) {
                docType = EveAdminSystemModels.clean(o, "doc_type", "");
            }
            String page1Heading = EveAdminSystemModels.clean(o, "page1Heading", "");
            if (page1Heading.isEmpty()) {
                page1Heading = EveAdminSystemModels.clean(o, "page1_heading", "");
            }
            String mirrorSourceUrl = EveAdminSystemModels.clean(o, "mirrorSourceUrl", "");
            String sourceMirrorHost = EveAdminSystemModels.clean(o, "sourceMirrorHost", "");
            String gateRejectReason = EveAdminSystemModels.clean(o, "gateRejectReason", "");
            List<String> availSubjects = parseStringList(o.optJSONArray("availableSubjects"));
            List<String> availPapers = parseStringList(o.optJSONArray("availablePapers"));
            JSONObject gateObj = o.optJSONObject("gateResult");
            if (gateObj != null) {
                if (gateDecision.isEmpty()) {
                    gateDecision = EveAdminSystemModels.clean(gateObj, "decision", "");
                }
                if (docType.isEmpty()) {
                    docType = EveAdminSystemModels.clean(gateObj, "doc_type", "");
                }
                if (page1Heading.isEmpty()) {
                    page1Heading = EveAdminSystemModels.clean(gateObj, "page1_heading", "");
                }
                if (sourceMirrorHost.isEmpty()) {
                    sourceMirrorHost = EveAdminSystemModels.clean(gateObj, "sourceMirrorHost", "");
                }
                if (availPapers.isEmpty()) {
                    availPapers = parseStringList(gateObj.optJSONArray("availablePapers"));
                }
                if (gateRejectReason.isEmpty()
                        && ("REJECT".equalsIgnoreCase(gateDecision)
                        || "NEEDS_SUBJECT".equalsIgnoreCase(gateDecision)
                        || "NEEDS_PAPER".equalsIgnoreCase(gateDecision))) {
                    gateRejectReason = EveAdminSystemModels.clean(gateObj, "reason", "");
                }
            }
            if (gateRejectReason.isEmpty() && !o.optBoolean("staged", false)
                    && ("doc_gate_rejected".equalsIgnoreCase(failReason)
                    || "needs_subject".equalsIgnoreCase(failReason)
                    || "needs_paper".equalsIgnoreCase(failReason)
                    || "REJECT".equalsIgnoreCase(gateDecision)
                    || "NEEDS_SUBJECT".equalsIgnoreCase(gateDecision)
                    || "NEEDS_PAPER".equalsIgnoreCase(gateDecision))) {
                gateRejectReason = reason;
            }
            StagedSyllabusResult parsedResult = new StagedSyllabusResult(
                    o.optBoolean("staged", false),
                    EveAdminSystemModels.clean(o, "syllabusUrl", ""),
                    EveAdminSystemModels.clean(o, "syllabusFileName", ""),
                    EveAdminSystemModels.clean(o, "officialSyllabusUrl", ""),
                    o.optLong("sizeBytes", 0L),
                    EveAdminSystemModels.clean(o, "sha256", ""),
                    reason,
                    EveAdminSystemModels.clean(o, "verificationStatus", "unverified"),
                    EveAdminSystemModels.clean(o, "captureMethod", ""),
                    EveAdminSystemModels.clean(o, "syllabusPageRange", ""),
                    EveAdminSystemModels.clean(o, "boardName", ""),
                    year,
                    EveAdminSystemModels.clean(o, "sourceUrl", ""),
                    failReason,
                    o.optBoolean("reusedFromVault", false),
                    docType,
                    page1Heading,
                    gateDecision,
                    gateRejectReason,
                    mirrorSourceUrl,
                    sourceMirrorHost,
                    EveAdminSystemModels.clean(o, "discoveryStatus", ""),
                    EveAdminSystemModels.clean(o, "documentId", ""),
                    EveAdminSystemModels.clean(o, "post", ""),
                    EveAdminSystemModels.clean(o, "level", ""),
                    EveAdminSystemModels.clean(o, "subject", ""),
                    EveAdminSystemModels.clean(o, "paper", ""),
                    EveAdminSystemModels.clean(o, "department", ""),
                    EveAdminSystemModels.clean(o, "stage", ""),
                    EveAdminSystemModels.clean(o, "paperRole", ""),
                    EveAdminSystemModels.clean(o, "sectionLabel", ""),
                    EveAdminSystemModels.clean(o, "adapterId", ""),
                    EveAdminSystemModels.clean(o, "recommendedPortalUrl", ""),
                    availSubjects,
                    availPapers,
                    ExtractedWrittenCredentials.fromJson(o.optJSONObject("extractedCredentials")));
            parsedResult.availableExams = Collections.unmodifiableList(parseStringList(o.optJSONArray("availableExams")));
            parsedResult.deviceFetchUrls = Collections.unmodifiableList(parseStringList(o.optJSONArray("deviceFetchUrls")));
            List<RecoveryCandidate> recList = new ArrayList<>();
            JSONArray recArr = o.optJSONArray("recoveryCandidates");
            if (recArr != null) {
                for (int i = 0; i < recArr.length(); i++) {
                    RecoveryCandidate rc = RecoveryCandidate.fromJson(recArr.optJSONObject(i));
                    if (rc != null) {
                        recList.add(rc);
                    }
                }
            }
            parsedResult.recoveryCandidates = Collections.unmodifiableList(recList);
            parsedResult.hostRecoveryUsed = o.optBoolean("hostRecoveryUsed", false);
            parsedResult.pendingReview = o.optBoolean("pendingReview", false) && !parsedResult.staged;
            parsedResult.readabilityReviewOnly = o.optBoolean("readabilityReviewOnly", false);
            parsedResult.reviewToken = EveAdminSystemModels.clean(o, "reviewToken", "");
            parsedResult.reviewOpId = EveAdminSystemModels.clean(o, "reviewOpId", "");
            parsedResult.sourceHost = EveAdminSystemModels.clean(o, "sourceHost", "");
            parsedResult.sourceKind = EveAdminSystemModels.clean(o, "sourceKind", "");
            parsedResult.officialVerified = o.optBoolean("officialVerified", parsedResult.isAuthoritativelyVerified());
            String rawOutline = EveAdminSystemModels.clean(o, "syllabusOutline", "");
            if (rawOutline.length() > 4000) rawOutline = rawOutline.substring(0, 4000).trim();
            parsedResult.syllabusOutline = rawOutline;
            parsedResult.syllabusOutlineStatus = EveAdminSystemModels.clean(o, "syllabusOutlineStatus",
                    rawOutline.isEmpty() ? "unavailable" : "extracted");
            parsedResult.syllabusOutlinePages = EveAdminSystemModels.clean(o, "syllabusOutlinePages", "");
            parsedResult.examIdentityStatus = EveAdminSystemModels.clean(o, "examIdentityStatus",
                    parsedResult.staged ? "resolved" : "unavailable");
            String fallbackDocStatus = parsedResult.isAuthoritativelyVerified()
                    ? "verified_attached"
                    : (parsedResult.staged || parsedResult.pendingReview ? "review_required" : "unavailable");
            parsedResult.documentStatus = EveAdminSystemModels.clean(o, "documentStatus", fallbackDocStatus);
            String fallbackMetaStatus = parsedResult.extractedCredentials != null
                    ? (parsedResult.extractedCredentials.reviewRequired ? "review_required" : "partial")
                    : "unavailable";
            parsedResult.metadataStatus = EveAdminSystemModels.clean(o, "metadataStatus", fallbackMetaStatus);
            parsedResult.actionableState = EveAdminSystemModels.clean(o, "actionableState", "");
            parsedResult.officialSearchUsed = o.optBoolean("officialSearchUsed", false);
            parsedResult.officialSearchCached = o.optBoolean("officialSearchCached", false);
            parsedResult.officialSearchStatus = EveAdminSystemModels.clean(o, "officialSearchStatus", "");
            return parsedResult;
        }
    }

    /** Pack 20A/20B: Result of POST /api/admin/ai/syllabus-recheck. */
    public static final class SyllabusRecheckResult {
        public final String examId;
        public final boolean rechecked;
        public final boolean revoked;
        public final String gateDecision;
        public final String reason;
        public final String docType;
        public final String page1Heading;
        public final String verifierVersion;

        public SyllabusRecheckResult(
                @Nullable String examId,
                boolean rechecked,
                boolean revoked,
                @Nullable String gateDecision,
                @Nullable String reason,
                @Nullable String docType,
                @Nullable String page1Heading,
                @Nullable String verifierVersion) {
            this.examId = examId != null ? examId.trim() : "";
            this.rechecked = rechecked;
            this.revoked = revoked;
            this.gateDecision = gateDecision != null ? gateDecision.trim() : "";
            this.reason = reason != null ? reason.trim() : "";
            this.docType = docType != null ? docType.trim() : "";
            this.page1Heading = page1Heading != null ? page1Heading.trim() : "";
            this.verifierVersion = verifierVersion != null ? verifierVersion.trim() : "";
        }

        public static SyllabusRecheckResult fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new SyllabusRecheckResult("", false, false, "", "No re-check response.", "", "", "");
            }
            JSONObject gateObj = o.optJSONObject("gateResult");
            String page1Heading = gateObj != null ? EveAdminSystemModels.clean(gateObj, "page1_heading", "") : "";
            return new SyllabusRecheckResult(
                    EveAdminSystemModels.clean(o, "examId", ""),
                    o.optBoolean("rechecked", false),
                    o.optBoolean("revoked", false),
                    EveAdminSystemModels.clean(o, "gateDecision", ""),
                    EveAdminSystemModels.clean(o, "reason", ""),
                    EveAdminSystemModels.clean(o, "docType", ""),
                    page1Heading,
                    EveAdminSystemModels.clean(o, "verifierVersion", ""));
        }
    }

    /** Pack 18/19: Result of POST /api/admin/ai/pdf-metadata (strictly from attached PDF bytes). */
    public static final class PdfMetadataResult {
        public final String boardName;
        public final String examName;
        public final int officialYear;
        public final String syllabusPageRange;
        public final String syllabusOutline;
        public final boolean isNotificationPdf;
        public final boolean scannedOrGarbled;
        public final String sha256;

        public PdfMetadataResult(
                @Nullable String boardName,
                @Nullable String examName,
                int officialYear,
                @Nullable String syllabusPageRange,
                @Nullable String syllabusOutline,
                boolean isNotificationPdf,
                boolean scannedOrGarbled,
                @Nullable String sha256) {
            this.boardName = boardName != null ? boardName.trim() : "";
            this.examName = examName != null ? examName.trim() : "";
            this.officialYear = Math.max(0, officialYear);
            this.syllabusPageRange = syllabusPageRange != null ? syllabusPageRange.trim() : "";
            this.syllabusOutline = syllabusOutline != null ? syllabusOutline.trim() : "";
            this.isNotificationPdf = isNotificationPdf;
            this.scannedOrGarbled = scannedOrGarbled;
            this.sha256 = sha256 != null ? sha256.trim() : "";
        }

        public static PdfMetadataResult fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new PdfMetadataResult("", "", 0, "", "", false, false, "");
            }
            int year = o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0));
            return new PdfMetadataResult(
                    EveAdminSystemModels.clean(o, "boardName", ""),
                    EveAdminSystemModels.clean(o, "examName", ""),
                    year,
                    EveAdminSystemModels.clean(o, "syllabusPageRange", ""),
                    EveAdminSystemModels.clean(o, "syllabusOutline", ""),
                    o.optBoolean("isNotificationPdf", false),
                    o.optBoolean("scannedOrGarbled", false),
                    EveAdminSystemModels.clean(o, "sha256", ""));
        }
    }

    /** Pack 8C: Lightweight live online exam suggestion item returned by /api/admin/ai/exam-suggest. */
    public static final class AiExamSuggestionItem {
        public final String officialName;
        public final String conductingBoard;
        public final String category;
        public final boolean isBundle;
        private boolean catalogLead;
        private boolean requiresScopeSelection;
        private List<String> paperVariants = Collections.emptyList();
        private String identityVerificationStatus = "unverified";
        private String documentVerificationStatus = "unverified";
        private String metadataVerificationStatus = "unverified";
        public boolean isCatalogLead() { return catalogLead; }
        public boolean requiresScopeSelection() { return requiresScopeSelection; }
        public List<String> getPaperVariants() { return paperVariants; }
        @NonNull public String getIdentityVerificationStatus() { return identityVerificationStatus; }
        @NonNull public String getDocumentVerificationStatus() { return documentVerificationStatus; }
        @NonNull public String getMetadataVerificationStatus() { return metadataVerificationStatus; }
        public boolean isIdentityVerified() {
            return isVerified || "verified_official".equals(identityVerificationStatus);
        }
        public boolean isIdentityIssuerBacked() {
            return isIdentityVerified() || "issuer_backed".equals(identityVerificationStatus);
        }
        private AiExamSuggestionItem markAsCatalogLead(boolean lead) {
            catalogLead = lead;
            return this;
        }
        private AiExamSuggestionItem withScopeSelection(boolean required) {
            requiresScopeSelection = required;
            return this;
        }
        private AiExamSuggestionItem withPaperVariants(@Nullable List<String> variants) {
            if (variants == null || variants.isEmpty()) {
                this.paperVariants = Collections.emptyList();
            } else {
                this.paperVariants = Collections.unmodifiableList(new ArrayList<>(variants));
            }
            return this;
        }
        public AiExamSuggestionItem withThreeWayVerification(
                @Nullable String identityStatus,
                @Nullable String documentStatus,
                @Nullable String metadataStatus) {
            this.identityVerificationStatus = normalizeThreeWayStatus(identityStatus, isVerified);
            this.documentVerificationStatus = normalizeDocThreeWayStatus(documentStatus, isVerified);
            this.metadataVerificationStatus = normalizeMetaThreeWayStatus(metadataStatus);
            return this;
        }
        private static String normalizeThreeWayStatus(@Nullable String raw, boolean legacyVerified) {
            String s = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
            if ("verified_official".equals(s) || "issuer_backed".equals(s)) return s;
            return legacyVerified ? "verified_official" : "unverified";
        }
        private static String normalizeDocThreeWayStatus(@Nullable String raw, boolean legacyVerified) {
            String s = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
            if ("verified_official".equals(s) || "admin_uploaded".equals(s)) return s;
            return legacyVerified ? "verified_official" : "unverified";
        }
        private static String normalizeMetaThreeWayStatus(@Nullable String raw) {
            String s = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
            if ("verified_official".equals(s) || "partial".equals(s)) return s;
            return "unverified";
        }
        public final String shortMeta;
        public final String verificationStatus;
        public final boolean isVerified;
        public final int questionCount;
        public final double totalMarks;
        public final int timeLimitMinutes;
        public final String marksPerQuestion;
        public final String negativeMarkFraction;
        public final String officialWebsiteUrl;
        public final int officialYear;
        public final boolean advisoryFifthOptionSuggested;
        public final String advisoryFifthOptionReason;
        public final List<String> sourceUrls;

        public AiExamSuggestionItem(
                String officialName,
                String conductingBoard,
                String category,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                String marksPerQuestion,
                String negativeMarkFraction,
                String officialWebsiteUrl,
                int officialYear,
                boolean isBundle,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable List<String> sourceUrls) {
            this(officialName, conductingBoard, category, questionCount, totalMarks, timeLimitMinutes,
                    marksPerQuestion, negativeMarkFraction, officialWebsiteUrl, officialYear,
                    isBundle, "", "unverified", advisoryFifthOptionSuggested, advisoryFifthOptionReason, sourceUrls);
        }

        public AiExamSuggestionItem(
                String officialName,
                String conductingBoard,
                String category,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                String marksPerQuestion,
                String negativeMarkFraction,
                String officialWebsiteUrl,
                int officialYear,
                boolean isBundle,
                @Nullable String shortMeta,
                @Nullable String verificationStatus,
                boolean advisoryFifthOptionSuggested,
                String advisoryFifthOptionReason,
                @Nullable List<String> sourceUrls) {
            this.officialName = officialName != null ? officialName.trim() : "";
            this.conductingBoard = conductingBoard != null ? conductingBoard.trim() : "";
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.isBundle = isBundle;
            this.shortMeta = shortMeta != null ? shortMeta.trim() : "";
            String ver = verificationStatus != null ? verificationStatus.trim().toLowerCase(Locale.US) : "unverified";
            this.verificationStatus = ("verified".equals(ver) || "verified_official".equals(ver))
                    ? "verified_official" : "unverified";
            this.isVerified = "verified_official".equals(this.verificationStatus);
            this.questionCount = Math.max(0, questionCount);
            this.totalMarks = totalMarks > 0.0 ? totalMarks : 0.0;
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
            this.marksPerQuestion = marksPerQuestion != null ? marksPerQuestion.trim() : "";
            this.negativeMarkFraction = negativeMarkFraction != null ? negativeMarkFraction.trim() : "";
            this.officialWebsiteUrl = officialWebsiteUrl != null ? officialWebsiteUrl.trim() : "";
            this.officialYear = Math.max(0, officialYear);
            this.advisoryFifthOptionSuggested = advisoryFifthOptionSuggested;
            this.advisoryFifthOptionReason = advisoryFifthOptionReason != null ? advisoryFifthOptionReason.trim() : "";
            this.sourceUrls = sourceUrls != null
                    ? Collections.unmodifiableList(new ArrayList<>(sourceUrls))
                    : Collections.emptyList();
        }

        public boolean hasCorePattern() {
            return questionCount > 0 && totalMarks > 0.0 && timeLimitMinutes > 0;
        }

        public String formatCompactSubtitle() {
            StringBuilder sb = new StringBuilder();
            if (!conductingBoard.isEmpty()) {
                sb.append(conductingBoard);
            }
            if (!shortMeta.isEmpty()) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append(shortMeta);
                return sb.toString();
            }
            if (!category.isEmpty()) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append(category);
            }
            if (questionCount > 0) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append(questionCount).append(" Qs");
            }
            if (totalMarks > 0.0) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append(MarkingRules.formatCompactNumber(totalMarks)).append("m");
            }
            if (timeLimitMinutes > 0) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append(timeLimitMinutes).append(" min");
            }
            if (!negativeMarkFraction.isEmpty()) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append("0".equals(negativeMarkFraction) ? "No neg" : ("-" + negativeMarkFraction));
            }
            return sb.toString();
        }

        public static AiExamSuggestionItem fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new AiExamSuggestionItem("", "", "General", 0, 0.0, 0, "", "", "", 0, false, "", "unverified", false, "", null);
            }
            int qs = o.isNull("questionCount") ? 0 : Math.max(0, o.optInt("questionCount", 0));
            double marks = o.isNull("totalMarks") ? 0.0 : o.optDouble("totalMarks", 0.0);
            if (Double.isNaN(marks) || Double.isInfinite(marks) || marks < 0.0) marks = 0.0;
            int mins = o.isNull("timeLimitMinutes") ? 0 : Math.max(0, o.optInt("timeLimitMinutes", 0));
            int year = o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0));
            JSONObject adv = o.optJSONObject("advisoryFifthOption");
            boolean advSuggested = adv != null && adv.optBoolean("suggested", false);
            String advReason = adv != null ? EveAdminSystemModels.clean(adv, "reason", "") : "";
            List<String> urls = new ArrayList<>();
            JSONArray urlArr = o.optJSONArray("sourceUrls");
            if (urlArr != null) {
                for (int i = 0; i < urlArr.length(); i++) {
                    String u = urlArr.optString(i, "").trim();
                    if (!u.isEmpty()) urls.add(u);
                }
            }
            return new AiExamSuggestionItem(
                    EveAdminSystemModels.clean(o, "officialName", ""),
                    EveAdminSystemModels.clean(o, "conductingBoard", ""),
                    EveAdminSystemModels.clean(o, "category", "General"),
                    qs, marks, mins,
                    EveAdminSystemModels.clean(o, "marksPerQuestion", ""),
                    EveAdminSystemModels.clean(o, "negativeMarkFraction", ""),
                    EveAdminSystemModels.clean(o, "officialWebsiteUrl", ""),
                    year,
                    o.optBoolean("isBundle", false),
                    EveAdminSystemModels.clean(o, "shortMeta", ""),
                    EveAdminSystemModels.clean(o, "verificationStatus", "unverified"),
                    advSuggested,
                    advReason,
                    urls)
                    .withThreeWayVerification(
                            EveAdminSystemModels.clean(o, "identityVerificationStatus", ""),
                            EveAdminSystemModels.clean(o, "documentVerificationStatus", ""),
                            EveAdminSystemModels.clean(o, "metadataVerificationStatus", ""));
        }
    }

    /** EVE-P3-4A R1: Typed match row from GET /api/admin/ai/catalog-search data.matches. */
    public static final class CatalogSearchMatch {
        public final String id;
        public final String displayName;
        public final String boardKey;
        public final String boardName;
        public final String stateCode;
        public final String category;
        public final int officialYear;
        public final String portalSeedUrl;
        public final String sourceCategory;
        public final int score;
        public final boolean requiresScopeSelection;

        public CatalogSearchMatch(
                String id,
                String displayName,
                String boardKey,
                String boardName,
                String stateCode,
                String category,
                int officialYear,
                String portalSeedUrl,
                String sourceCategory,
                int score,
                boolean requiresScopeSelection) {
            this.id = id != null ? id.trim() : "";
            this.displayName = displayName != null ? displayName.trim() : "";
            this.boardKey = boardKey != null ? boardKey.trim() : "";
            this.boardName = boardName != null ? boardName.trim() : "";
            this.stateCode = stateCode != null ? stateCode.trim() : "IN";
            this.category = category != null ? category.trim() : "";
            this.officialYear = Math.max(0, officialYear);
            this.portalSeedUrl = portalSeedUrl != null ? portalSeedUrl.trim() : "";
            this.sourceCategory = sourceCategory != null ? sourceCategory.trim() : "directory_seed";
            this.score = score;
            this.requiresScopeSelection = requiresScopeSelection;
        }

        public static CatalogSearchMatch fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new CatalogSearchMatch("", "", "", "", "IN", "", 0, "", "directory_seed", 0, true);
            }
            int yr = o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0));
            return new CatalogSearchMatch(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "displayName", ""),
                    EveAdminSystemModels.clean(o, "boardKey", ""),
                    EveAdminSystemModels.clean(o, "boardName", ""),
                    EveAdminSystemModels.clean(o, "stateCode", "IN"),
                    EveAdminSystemModels.clean(o, "category", ""),
                    yr,
                    EveAdminSystemModels.clean(o, "portalSeedUrl", ""),
                    EveAdminSystemModels.clean(o, "sourceCategory", "directory_seed"),
                    o.optInt("score", 0),
                    o.optBoolean("requiresScopeSelection", true));
        }
    }

    /** EVE-P3-4A R1: Authority entry from GET /api/admin/ai/catalog-search data.authorities. */
    public static final class CatalogAuthorityEntry {
        public final String boardKey;
        public final String displayName;
        public final String stateCode;
        public final List<String> officialHosts;

        public CatalogAuthorityEntry(
                String boardKey,
                String displayName,
                String stateCode,
                @Nullable List<String> officialHosts) {
            this.boardKey = boardKey != null ? boardKey.trim() : "";
            this.displayName = displayName != null ? displayName.trim() : "";
            this.stateCode = stateCode != null ? stateCode.trim() : "IN";
            this.officialHosts = officialHosts != null
                    ? Collections.unmodifiableList(new ArrayList<>(officialHosts))
                    : Collections.emptyList();
        }

        public static CatalogAuthorityEntry fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new CatalogAuthorityEntry("", "", "IN", null);
            }
            List<String> hosts = new ArrayList<>();
            JSONArray arr = o.optJSONArray("officialHosts");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String h = arr.optString(i, "").trim();
                    if (!h.isEmpty()) hosts.add(h);
                }
            }
            return new CatalogAuthorityEntry(
                    EveAdminSystemModels.clean(o, "boardKey", ""),
                    EveAdminSystemModels.clean(o, "displayName", ""),
                    EveAdminSystemModels.clean(o, "stateCode", "IN"),
                    hosts);
        }
    }

    /** EVE-P3-4A R1 + Batch 1.7 R15: Response envelope for GET /api/admin/ai/catalog-search including cachedLeads. */
    public static final class CatalogSearchResult {
        public final String query;
        public final List<CatalogSearchMatch> matches;
        public final List<CatalogAuthorityEntry> authorities;
        public final List<JSONObject> cachedLeads;
        public final long elapsedMs;

        public CatalogSearchResult(
                String query,
                @Nullable List<CatalogSearchMatch> matches,
                @Nullable List<CatalogAuthorityEntry> authorities,
                long elapsedMs) {
            this(query, matches, authorities, null, elapsedMs);
        }

        public CatalogSearchResult(
                String query,
                @Nullable List<CatalogSearchMatch> matches,
                @Nullable List<CatalogAuthorityEntry> authorities,
                @Nullable List<JSONObject> cachedLeads,
                long elapsedMs) {
            this.query = query != null ? query.trim() : "";
            this.matches = matches != null
                    ? Collections.unmodifiableList(new ArrayList<>(matches))
                    : Collections.emptyList();
            this.authorities = authorities != null
                    ? Collections.unmodifiableList(new ArrayList<>(authorities))
                    : Collections.emptyList();
            this.cachedLeads = cachedLeads != null
                    ? Collections.unmodifiableList(new ArrayList<>(cachedLeads))
                    : Collections.emptyList();
            this.elapsedMs = Math.max(0L, elapsedMs);
        }

        public static CatalogSearchResult fromJson(@Nullable String query, @Nullable JSONObject root) {
            if (root == null) {
                return new CatalogSearchResult(query, null, null, null, 0L);
            }
            JSONObject data = root.optJSONObject("data");
            JSONObject envelope = data != null ? data : root;
            List<CatalogSearchMatch> matchList = new ArrayList<>();
            JSONArray mArr = envelope.optJSONArray("matches");
            if (mArr != null) {
                for (int i = 0; i < mArr.length(); i++) {
                    CatalogSearchMatch m = CatalogSearchMatch.fromJson(mArr.optJSONObject(i));
                    if (!m.displayName.isEmpty()) {
                        matchList.add(m);
                    }
                }
            }
            List<CatalogAuthorityEntry> authList = new ArrayList<>();
            JSONArray aArr = envelope.optJSONArray("authorities");
            if (aArr != null) {
                for (int i = 0; i < aArr.length(); i++) {
                    CatalogAuthorityEntry a = CatalogAuthorityEntry.fromJson(aArr.optJSONObject(i));
                    if (!a.displayName.isEmpty()) {
                        authList.add(a);
                    }
                }
            }
            List<JSONObject> leadList = new ArrayList<>();
            JSONArray cArr = envelope.optJSONArray("cachedLeads");
            if (cArr != null) {
                java.util.Set<String> seenUrls = new java.util.HashSet<>();
                for (int i = 0; i < cArr.length(); i++) {
                    JSONObject lead = cArr.optJSONObject(i);
                    if (lead == null) continue;
                    String url = EveAdminSystemModels.clean(lead, "url", "");
                    if (url.isEmpty() || !url.startsWith("https://") || !seenUrls.add(url)) continue;
                    leadList.add(lead);
                }
            }
            JSONObject trace = envelope.optJSONObject("trace");
            long elapsed = trace != null ? Math.max(0L, trace.optLong("elapsedMs", 0L)) : 0L;
            return new CatalogSearchResult(query, matchList, authList, leadList, elapsed);
        }

        /**
         * Convert catalog/authority matches into editor suggestion items without
         * minting authoritative `verified_official` status from a search read alone.
         */
        @NonNull
        public AiExamSuggestResult toSuggestResult() {
            List<AiExamSuggestionItem> items = new ArrayList<>();
            java.util.Set<String> seenNames = new java.util.HashSet<>();
            for (CatalogSearchMatch m : matches) {
                if (m.displayName.isEmpty()) continue;
                // EVE-4B Batch 2.1 (R3): NEVER turn directory_seed entries or raw typed text into fake selectable exam cards.
                if ("directory_seed".equals(m.sourceCategory)) continue;
                String dedupeKey = m.displayName.toLowerCase(java.util.Locale.US) + "|" + m.boardKey;
                if (!seenNames.add(dedupeKey)) continue;
                String boardLabel = !m.boardName.isEmpty() ? m.boardName : m.boardKey.toUpperCase(java.util.Locale.US);
                String badge = "scope_option".equals(m.sourceCategory) ? "Search official site"
                        : EveAdminExamEditorHelper.honestCatalogSourceBadge(m.sourceCategory);
                String meta = badge
                        + (!boardLabel.isEmpty() ? (" \u2022 " + boardLabel) : "")
                        + (m.officialYear >= 1990 ? (" \u2022 " + m.officialYear) : "")
                        + (m.requiresScopeSelection ? " \u2022 Select scope" : "");
                List<String> seeds = new ArrayList<>();
                if (!m.portalSeedUrl.isEmpty()) {
                    seeds.add(m.portalSeedUrl);
                }
                String verStatus = "vault_verified".equals(m.sourceCategory) ? "verified_official" : "unverified";
                String idVer = "vault_verified".equals(m.sourceCategory)
                        ? "verified_official"
                        : ("adapter_listing".equals(m.sourceCategory)
                                || "admin_curated".equals(m.sourceCategory)
                                || "scope_option".equals(m.sourceCategory)
                                        ? "issuer_backed" : "unverified");
                String docVer = "vault_verified".equals(m.sourceCategory) ? "verified_official" : "unverified";
                items.add(new AiExamSuggestionItem(
                        m.displayName,
                        boardLabel,
                        m.category != null ? m.category : "",
                        0,
                        0.0,
                        0,
                        "",
                        "",
                        m.portalSeedUrl,
                        m.officialYear,
                        false,
                        meta,
                        verStatus,
                        false,
                        "",
                        seeds).markAsCatalogLead(true).withScopeSelection(m.requiresScopeSelection)
                        .withThreeWayVerification(idVer, docVer, "unverified"));
            }
            // EVE-4B Batch 2.1 (R3): Authority directory records NEVER become fake "Board Seed" cards echoing typed text.
            // EVE-4B Batch 2.0 (R2): Raw Tavily cached web URLs (cachedLeads) are NEVER rendered
            // as Exam Name dropdown suggestions. Only structured Exam Identity entries belong here.
            int cap = Math.min(5, items.size());
            List<AiExamSuggestionItem> capped = cap < items.size()
                    ? new ArrayList<>(items.subList(0, cap))
                    : items;
            return new AiExamSuggestResult(
                    query,
                    capped,
                    false,
                    "local_catalog",
                    "",
                    false,
                    System.currentTimeMillis(),
                    false,
                    "catalog_local",
                    false,
                    200,
                    0L);
        }
    }

    /** Pack 8C: Response envelope for /api/admin/ai/exam-suggest. */
    public static final class AiExamSuggestResult {
        public final String query;
        public final List<AiExamSuggestionItem> suggestions;
        public final boolean grounded;
        public final String modelUsed;
        public final String keySlot;
        public final boolean cached;
        public final long fetchedAt;
        public final boolean isFallback;
        public final String aiEnrichmentStatus;
        public final boolean retryable;
        public final int httpStatus;
        public final long retryAfterMs;
        public final String diagEndpoint;
        public final String diagErrorCode;
        public final String diagRequestId;
        public final String diagWorkerVersion;
        public final int diagConfiguredKeyCount;
        public final int diagFallbackCount;

        public AiExamSuggestResult(
                String query,
                @Nullable List<AiExamSuggestionItem> suggestions,
                boolean grounded,
                String modelUsed,
                String keySlot,
                boolean cached,
                long fetchedAt) {
            this(query, suggestions, grounded, modelUsed, keySlot, cached, fetchedAt,
                    false, "", false, 200, 0L);
        }

        public AiExamSuggestResult(
                String query,
                @Nullable List<AiExamSuggestionItem> suggestions,
                boolean grounded,
                String modelUsed,
                String keySlot,
                boolean cached,
                long fetchedAt,
                boolean isFallback,
                @Nullable String aiEnrichmentStatus,
                boolean retryable,
                int httpStatus,
                long retryAfterMs) {
            this(query, suggestions, grounded, modelUsed, keySlot, cached, fetchedAt,
                    isFallback, aiEnrichmentStatus, retryable, httpStatus, retryAfterMs,
                    "", "", "", "", -1, 0);
        }

        public AiExamSuggestResult(
                String query,
                @Nullable List<AiExamSuggestionItem> suggestions,
                boolean grounded,
                String modelUsed,
                String keySlot,
                boolean cached,
                long fetchedAt,
                boolean isFallback,
                @Nullable String aiEnrichmentStatus,
                boolean retryable,
                int httpStatus,
                long retryAfterMs,
                @Nullable String diagEndpoint,
                @Nullable String diagErrorCode,
                @Nullable String diagRequestId,
                @Nullable String diagWorkerVersion,
                int diagConfiguredKeyCount,
                int diagFallbackCount) {
            this.query = query != null ? query.trim() : "";
            this.suggestions = suggestions != null
                    ? Collections.unmodifiableList(new ArrayList<>(suggestions))
                    : Collections.emptyList();
            this.grounded = grounded;
            this.modelUsed = modelUsed != null ? modelUsed.trim() : "";
            this.keySlot = keySlot != null ? keySlot.trim() : "";
            this.cached = cached;
            this.fetchedAt = fetchedAt;
            this.isFallback = isFallback;
            this.aiEnrichmentStatus = aiEnrichmentStatus != null ? aiEnrichmentStatus.trim() : "";
            this.retryable = retryable;
            this.httpStatus = httpStatus;
            this.retryAfterMs = Math.max(0L, retryAfterMs);
            this.diagEndpoint = diagEndpoint != null ? diagEndpoint.trim() : "";
            this.diagErrorCode = diagErrorCode != null ? diagErrorCode.trim() : "";
            this.diagRequestId = diagRequestId != null ? diagRequestId.trim() : "";
            this.diagWorkerVersion = diagWorkerVersion != null ? diagWorkerVersion.trim() : "";
            this.diagConfiguredKeyCount = diagConfiguredKeyCount;
            this.diagFallbackCount = Math.max(0, diagFallbackCount);
        }

        /**
         * R1: Safely parse backend-provided fallbackSuggestions strictly for HTTP 429 or 503.
         * Never reinterprets authentication (401/403) or unrelated errors as successful discovery.
         */
        @Nullable
        public static AiExamSuggestResult parseFallbackSuggestionsFromErrorBody(
                @Nullable String query,
                @Nullable String rawErrorBody,
                int httpStatus,
                long retryAfterMs) {
            if (httpStatus != 429 && httpStatus != 503) {
                return null;
            }
            if (rawErrorBody == null || rawErrorBody.trim().isEmpty()) {
                return null;
            }
            try {
                JSONObject o = new JSONObject(rawErrorBody);
                JSONArray arr = o.optJSONArray("fallbackSuggestions");
                if (arr == null || arr.length() == 0) {
                    return null;
                }
                List<AiExamSuggestionItem> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject itemObj = arr.optJSONObject(i);
                    if (itemObj == null) continue;
                    AiExamSuggestionItem item = AiExamSuggestionItem.fromJson(itemObj);
                    if (!item.officialName.isEmpty()) {
                        list.add(item);
                    }
                }
                if (list.isEmpty()) {
                    return null;
                }
                String status = EveAdminSystemModels.clean(o, "aiEnrichmentStatus",
                        httpStatus == 429 ? "rate_limited" : "unavailable");
                boolean retryable = o.optBoolean("retryable", httpStatus == 429);
                JSONObject diag = o.optJSONObject("diagnostics");
                String diagEndpoint = diag != null ? EveAdminSystemModels.clean(diag, "endpoint", "") : "";
                String diagErrCode = diag != null ? EveAdminSystemModels.clean(diag, "errorCode", "") : EveAdminSystemModels.clean(o, "code", "");
                String diagReqId = diag != null ? EveAdminSystemModels.clean(diag, "requestId", "") : "";
                String diagVer = diag != null ? EveAdminSystemModels.clean(diag, "workerVersion", "") : "";
                int diagKeys = diag != null && diag.has("configuredKeyCount") ? diag.optInt("configuredKeyCount", -1) : -1;
                int diagFb = diag != null ? diag.optInt("fallbackCount", list.size()) : list.size();
                return new AiExamSuggestResult(
                        query,
                        list,
                        false,
                        "",
                        "",
                        false,
                        System.currentTimeMillis(),
                        true,
                        status,
                        retryable,
                        httpStatus,
                        retryAfterMs,
                        diagEndpoint,
                        diagErrCode,
                        diagReqId,
                        diagVer,
                        diagKeys,
                        diagFb);
            } catch (JSONException ignored) {
                return null;
            }
        }

        /**
         * R16: "ok", "cache_hit", and empty status represent successful (non-fallback) enrichment.
         * Only degraded statuses ("rate_limited", "unavailable", "timeout", "invalid_output") are fallbacks.
         */
        public static boolean isFallbackEnrichStatus(@Nullable String status) {
            String clean = status != null ? status.trim().toLowerCase(Locale.US) : "";
            return !clean.isEmpty() && !"ok".equals(clean) && !"cache_hit".equals(clean);
        }

        /** EVE-4B Batch 2.0 (R2): Structured Exam Identity Card DTO (parsed off main thread). */
        public static final int MAX_IDENTITY_CARDS = 5;

        public static AiExamSuggestionItem fromIdentityCardJson(@Nullable JSONObject card) {
            if (card == null) return null;
            String name = EveAdminSystemModels.clean(card, "officialName", "");
            if (name.isEmpty()) return null;
            // Defense in depth: never render a raw URL or hash PDF filename as an Exam Card.
            if (name.startsWith("http://") || name.startsWith("https://") || name.toLowerCase(Locale.US).endsWith(".pdf")) {
                return null;
            }
            String board = EveAdminSystemModels.clean(card, "conductingBoard", "");
            String cat = EveAdminSystemModels.clean(card, "category", "General");
            String domain = EveAdminSystemModels.clean(card, "officialDomain", "");
            boolean domainAllowlisted = card.optBoolean("officialDomainAllowlisted", false);
            String portalSeed = EveAdminSystemModels.clean(card, "portalSeedUrl", "");
            if (portalSeed.isEmpty() && domainAllowlisted && !domain.isEmpty()) {
                portalSeed = "https://" + domain + "/";
            }
            int mins = card.isNull("timeLimitMinutes") ? 0 : Math.max(0, card.optInt("timeLimitMinutes", 0));
            int officialYear = card.isNull("officialYear") ? 0 : Math.max(0, card.optInt("officialYear", 0));
            String neg = EveAdminSystemModels.clean(card, "negativeMarkFraction", "");
            boolean isBundle = card.optBoolean("isBundle", false);
            boolean isCatalogLead = card.optBoolean("isCatalogLead", false);
            String meta = EveAdminSystemModels.clean(card, "shortMeta", "");
            String verStatus = EveAdminSystemModels.clean(card, "verificationStatus", "unverified");
            String idVerStatus = EveAdminSystemModels.clean(card, "identityVerificationStatus",
                    "verified_official".equals(verStatus) ? "verified_official" : (domainAllowlisted ? "verified_official" : "unverified"));
            String docVerStatus = EveAdminSystemModels.clean(card, "documentVerificationStatus",
                    "verified_official".equals(verStatus) ? "verified_official" : "unverified");
            String metaVerStatus = EveAdminSystemModels.clean(card, "metadataVerificationStatus", "unverified");
            JSONObject adv = card.optJSONObject("advisoryFifthOption");
            boolean advSug = adv != null && adv.optBoolean("suggested", false);
            String advReason = adv != null ? EveAdminSystemModels.clean(adv, "reason", "") : "";
            List<String> paperVariants = new ArrayList<>();
            JSONArray pvArr = card.optJSONArray("paperVariants");
            if (pvArr != null) {
                for (int i = 0; i < pvArr.length(); i++) {
                    String pv = pvArr.optString(i, "").trim();
                    if (!pv.isEmpty() && !paperVariants.contains(pv)) {
                        paperVariants.add(pv);
                    }
                }
            }
            List<String> seeds = !portalSeed.isEmpty()
                    ? Collections.singletonList(portalSeed)
                    : Collections.emptyList();
            return new AiExamSuggestionItem(
                    name,
                    board,
                    cat,
                    0,
                    0.0,
                    mins,
                    "",
                    neg,
                    portalSeed,
                    officialYear,
                    isBundle,
                    meta,
                    verStatus,
                    advSug,
                    advReason,
                    seeds)
                    .markAsCatalogLead(isCatalogLead)
                    .withPaperVariants(paperVariants)
                    .withScopeSelection(isBundle || paperVariants.size() > 1)
                    .withThreeWayVerification(idVerStatus, docVerStatus, metaVerStatus);
        }

        public static AiExamSuggestResult fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new AiExamSuggestResult("", null, false, "", "", false, 0L);
            }
            List<AiExamSuggestionItem> list = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            // Prefer structured identityCards[] (capped at 5) over legacy suggestions[].
            JSONArray idArr = o.optJSONArray("identityCards");
            if (idArr != null && idArr.length() > 0) {
                for (int i = 0; i < idArr.length() && list.size() < MAX_IDENTITY_CARDS; i++) {
                    AiExamSuggestionItem item = fromIdentityCardJson(idArr.optJSONObject(i));
                    if (item == null) continue;
                    String key = item.officialName.toLowerCase(Locale.US) + "|" + item.conductingBoard.toLowerCase(Locale.US);
                    if (seen.add(key)) {
                        list.add(item);
                    }
                }
            }
            if (list.isEmpty()) {
                JSONArray arr = o.optJSONArray("suggestions");
                if (arr != null) {
                    for (int i = 0; i < arr.length() && list.size() < MAX_IDENTITY_CARDS; i++) {
                        JSONObject itemObj = arr.optJSONObject(i);
                        if (itemObj == null) continue;
                        AiExamSuggestionItem item = AiExamSuggestionItem.fromJson(itemObj);
                        if (!item.officialName.isEmpty()) {
                            String key = item.officialName.toLowerCase(Locale.US) + "|" + item.conductingBoard.toLowerCase(Locale.US);
                            if (seen.add(key)) {
                                list.add(item);
                            }
                        }
                    }
                }
            }
            String enrichStatus = EveAdminSystemModels.clean(o, "aiEnrichmentStatus", "");
            boolean fallback = isFallbackEnrichStatus(enrichStatus);
            JSONObject diag = o.optJSONObject("diagnostics");
            String diagEndpoint = diag != null ? EveAdminSystemModels.clean(diag, "endpoint", "") : "";
            String diagErrCode = diag != null ? EveAdminSystemModels.clean(diag, "errorCode", "") : "";
            String diagReqId = diag != null ? EveAdminSystemModels.clean(diag, "requestId", "") : "";
            String diagVer = diag != null ? EveAdminSystemModels.clean(diag, "workerVersion", "") : "";
            int diagKeys = diag != null && diag.has("configuredKeyCount") ? diag.optInt("configuredKeyCount", -1) : -1;
            int diagFb = diag != null ? diag.optInt("fallbackCount", 0) : 0;
            return new AiExamSuggestResult(
                    EveAdminSystemModels.clean(o, "query", ""),
                    list,
                    o.optBoolean("grounded", false),
                    EveAdminSystemModels.clean(o, "modelUsed", ""),
                    EveAdminSystemModels.clean(o, "keySlot", ""),
                    o.optBoolean("cached", false),
                    o.optLong("fetchedAt", 0L),
                    fallback,
                    enrichStatus,
                    o.optBoolean("retryable", false),
                    200,
                    0L,
                    diagEndpoint,
                    diagErrCode,
                    diagReqId,
                    diagVer,
                    diagKeys,
                    diagFb);
        }
    }

    public static final class AdminGeneratedTestItem {
        public final String id;
        public final String examId;
        public final String examName;
        public final String testNumber;
        public final String title;
        public final String status;
        public final int questionCount;
        public final long generatedAtMs;
        public final String validationError;
        public final String avatarUrl;
        public final String avatarEmoji;
        public final int avatarColor;
        public final String promptUsed;
        public final String syllabusUsed;
        public final String aiProvider;
        public final String aiModel;
        public final String topicId;
        public final String topicTitle;
        public final String testKind;
        public final String cycleTag;
        public final String reviewStatus;
        public final String reviewNote;
        public final int timeLimitMinutes;
        public final String difficulty;
        public final String difficultyMode;
        public final boolean hasCustomAvatar;
        public final String avatarSource;
        public final String validationStatus;
        public final String validationReportJson;

        public AdminGeneratedTestItem(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                String status,
                int questionCount,
                long generatedAtMs,
                String validationError) {
            this(id, examId, examName, testNumber, title, status, questionCount, generatedAtMs, validationError, "", "", -1);
        }

        public AdminGeneratedTestItem(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                String status,
                int questionCount,
                long generatedAtMs,
                String validationError,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor) {
            this(id, examId, examName, testNumber, title, status, questionCount, generatedAtMs, validationError,
                    avatarUrl, avatarEmoji, avatarColor, "", "", "", "");
        }

        public AdminGeneratedTestItem(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                String status,
                int questionCount,
                long generatedAtMs,
                String validationError,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String promptUsed,
                String syllabusUsed,
                String aiProvider,
                String aiModel) {
            this(id, examId, examName, testNumber, title, status, questionCount, generatedAtMs, validationError,
                    avatarUrl, avatarEmoji, avatarColor, promptUsed, syllabusUsed, aiProvider, aiModel,
                    "", "", "full", "");
        }

        public AdminGeneratedTestItem(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                String status,
                int questionCount,
                long generatedAtMs,
                String validationError,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String promptUsed,
                String syllabusUsed,
                String aiProvider,
                String aiModel,
                String topicId,
                String topicTitle,
                String testKind,
                String cycleTag) {
            this(id, examId, examName, testNumber, title, status, questionCount, generatedAtMs,
                    validationError, avatarUrl, avatarEmoji, avatarColor, promptUsed, syllabusUsed,
                    aiProvider, aiModel, topicId, topicTitle, testKind, cycleTag, "", "", 0);
        }

        public AdminGeneratedTestItem(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                String status,
                int questionCount,
                long generatedAtMs,
                String validationError,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String promptUsed,
                String syllabusUsed,
                String aiProvider,
                String aiModel,
                String topicId,
                String topicTitle,
                String testKind,
                String cycleTag,
                String reviewStatus,
                String reviewNote,
                int timeLimitMinutes) {
            this(id, examId, examName, testNumber, title, status, questionCount, generatedAtMs,
                    validationError, avatarUrl, avatarEmoji, avatarColor, promptUsed, syllabusUsed,
                    aiProvider, aiModel, topicId, topicTitle, testKind, cycleTag,
                    reviewStatus, reviewNote, timeLimitMinutes, "", "", false, "default", "", "");
        }

        public AdminGeneratedTestItem(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                String status,
                int questionCount,
                long generatedAtMs,
                String validationError,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String promptUsed,
                String syllabusUsed,
                String aiProvider,
                String aiModel,
                String topicId,
                String topicTitle,
                String testKind,
                String cycleTag,
                String reviewStatus,
                String reviewNote,
                int timeLimitMinutes,
                String difficulty,
                String difficultyMode,
                boolean hasCustomAvatar,
                String avatarSource,
                String validationStatus,
                String validationReportJson) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.testNumber = testNumber != null ? testNumber : "";
            this.title = title != null && !title.isEmpty() ? title : (testNumber != null ? testNumber : "Mock Test");
            this.status = status != null ? status.toLowerCase(Locale.US) : "draft";
            this.questionCount = questionCount;
            this.generatedAtMs = generatedAtMs;
            this.validationError = validationError != null ? validationError : "";
            this.avatarUrl = avatarUrl != null ? avatarUrl.trim() : "";
            this.avatarEmoji = avatarEmoji != null ? avatarEmoji.trim() : "";
            this.avatarColor = avatarColor;
            this.promptUsed = promptUsed != null ? promptUsed : "";
            this.syllabusUsed = syllabusUsed != null ? syllabusUsed : "";
            this.aiProvider = aiProvider != null ? aiProvider.trim() : "";
            this.aiModel = aiModel != null ? aiModel.trim() : "";
            this.topicId = topicId != null ? topicId.trim() : "";
            this.topicTitle = topicTitle != null ? topicTitle.trim() : "";
            String kind = testKind != null ? testKind.trim().toLowerCase(Locale.US) : "";
            if ("pyq".equals(kind)) {
                this.testKind = "pyq";
            } else if ("topic".equals(kind) || !this.topicId.isEmpty()) {
                this.testKind = "topic";
            } else {
                this.testKind = "full";
            }
            this.cycleTag = cycleTag != null ? cycleTag.trim() : "";
            this.reviewStatus = reviewStatus != null ? reviewStatus.trim().toLowerCase(Locale.US) : "";
            this.reviewNote = reviewNote != null ? reviewNote.trim() : "";
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
            this.difficulty = difficulty != null ? difficulty.trim().toLowerCase(Locale.US) : "";
            this.difficultyMode = difficultyMode != null ? difficultyMode.trim().toLowerCase(Locale.US) : "";
            this.hasCustomAvatar = hasCustomAvatar;
            this.avatarSource = avatarSource != null && !avatarSource.trim().isEmpty()
                    ? avatarSource.trim().toLowerCase(Locale.US)
                    : (hasCustomAvatar ? "test" : "default");
            this.validationStatus = validationStatus != null ? validationStatus.trim().toLowerCase(Locale.US) : "";
            this.validationReportJson = validationReportJson != null ? validationReportJson.trim() : "";
        }

        public AdminGeneratedTestItem withAvatar(String nextUrl, String nextEmoji, int nextColor) {
            return withResolvedAvatar(nextUrl, nextEmoji, nextColor, true, "test");
        }

        public AdminGeneratedTestItem withResolvedAvatar(
                String nextUrl,
                String nextEmoji,
                int nextColor,
                boolean nextHasCustomAvatar,
                String nextAvatarSource) {
            return new AdminGeneratedTestItem(id, examId, examName, testNumber, title, status, questionCount,
                    generatedAtMs, validationError, nextUrl, nextEmoji, nextColor,
                    promptUsed, syllabusUsed, aiProvider, aiModel, topicId, topicTitle, testKind, cycleTag,
                    reviewStatus, reviewNote, timeLimitMinutes,
                    difficulty, difficultyMode, nextHasCustomAvatar, nextAvatarSource,
                    validationStatus, validationReportJson);
        }

        public AdminGeneratedTestItem withTestKind(String nextKind, String nextTopicId, String nextTopicTitle) {
            return new AdminGeneratedTestItem(id, examId, examName, testNumber, title, status, questionCount,
                    generatedAtMs, validationError, avatarUrl, avatarEmoji, avatarColor,
                    promptUsed, syllabusUsed, aiProvider, aiModel, nextTopicId, nextTopicTitle, nextKind, cycleTag,
                    reviewStatus, reviewNote, timeLimitMinutes,
                    difficulty, difficultyMode, hasCustomAvatar, avatarSource,
                    validationStatus, validationReportJson);
        }

        public String getDifficultyDisplayLabel() {
            return formatDifficultyLabel(difficulty);
        }

        public boolean isCleanForApproval() {
            return "clean".equalsIgnoreCase(validationStatus) && validationError.isEmpty();
        }

        public String getValidationBadgeLabel() {
            if (!validationError.isEmpty()) {
                return "Needs Review";
            }
            if ("clean".equalsIgnoreCase(validationStatus)) {
                return "Clean";
            }
            if ("warnings".equalsIgnoreCase(validationStatus)) {
                return "Duplicates";
            }
            return "Needs Review";
        }

        public boolean needsReview() {
            return "needs_review".equalsIgnoreCase(reviewStatus);
        }

        public boolean isLive() {
            return "live".equalsIgnoreCase(status) || "published".equalsIgnoreCase(status);
        }

        public boolean isRejected() {
            return "rejected".equalsIgnoreCase(status);
        }

        public String providerDisplayLabel() {
            if ("assembled_from_question_bank".equalsIgnoreCase(promptUsed)) {
                return "Question Bank";
            }
            if (!aiProvider.isEmpty()) {
                return !aiModel.isEmpty() ? (aiProvider + " (" + aiModel + ")") : aiProvider;
            }
            return "AI Provider";
        }

        public static List<AdminGeneratedTestItem> parseList(JSONArray arr) {
            return EveAdminExamModels.parseGeneratedTestList(arr);
        }

        public boolean isPyq() {
            return "pyq".equalsIgnoreCase(testKind);
        }

        public boolean isTopicWise() {
            return "topic".equalsIgnoreCase(testKind);
        }

        public String getTestKindDisplayLabel() {
            if (isPyq()) return "PYQ";
            if (isTopicWise()) return !topicTitle.isEmpty() ? ("Topic: " + topicTitle) : "Topic-Wise";
            return "Full Mock";
        }
    }

    public static final class ExamTopicItem {
        public final String id;
        public final String examId;
        public final String title;
        public final String unitName;
        public final int syllabusWeight;
        public final int sortOrder;
        public final boolean isActive;
        public final int testCount;
        public final int questionCount;
        public final String difficultyOverride;
        public final long lastGeneratedAtMs;
        public final List<String> subtopics;
        public final String weightSource;
        public final String pyqYearsUsed;
        public final int recommendedQuestions;

        public ExamTopicItem(
                String id,
                String examId,
                String title,
                String unitName,
                int syllabusWeight,
                int sortOrder,
                boolean isActive,
                int testCount,
                int questionCount) {
            this(id, examId, title, unitName, syllabusWeight, sortOrder, isActive, testCount, questionCount, "", 0L,
                    null, "", "", 25);
        }

        public ExamTopicItem(
                String id,
                String examId,
                String title,
                String unitName,
                int syllabusWeight,
                int sortOrder,
                boolean isActive,
                int testCount,
                int questionCount,
                String difficultyOverride,
                long lastGeneratedAtMs) {
            this(id, examId, title, unitName, syllabusWeight, sortOrder, isActive, testCount, questionCount,
                    difficultyOverride, lastGeneratedAtMs, null, "", "", 25);
        }

        public ExamTopicItem(
                String id,
                String examId,
                String title,
                String unitName,
                int syllabusWeight,
                int sortOrder,
                boolean isActive,
                int testCount,
                int questionCount,
                String difficultyOverride,
                long lastGeneratedAtMs,
                @Nullable List<String> subtopics,
                @Nullable String weightSource,
                @Nullable String pyqYearsUsed,
                int recommendedQuestions) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.title = title != null ? title.trim() : "";
            this.unitName = unitName != null ? unitName.trim() : "";
            this.syllabusWeight = Math.max(0, syllabusWeight);
            this.sortOrder = Math.max(0, sortOrder);
            this.isActive = isActive;
            this.testCount = Math.max(0, testCount);
            this.questionCount = Math.max(0, questionCount);
            String d = difficultyOverride != null ? difficultyOverride.trim().toLowerCase(Locale.US) : "";
            this.difficultyOverride = ("easy".equals(d) || "medium".equals(d) || "hard".equals(d)
                    || "extra_hard".equals(d) || "mixed".equals(d) || "random".equals(d) || "adaptive".equals(d)) ? d : "";
            this.lastGeneratedAtMs = Math.max(0L, lastGeneratedAtMs);
            this.subtopics = subtopics != null && !subtopics.isEmpty()
                    ? Collections.unmodifiableList(new ArrayList<>(subtopics))
                    : Collections.emptyList();
            String ws = weightSource != null ? weightSource.trim().toLowerCase(Locale.US) : "";
            this.weightSource = ("official_blueprint".equals(ws) || "pyq_trend".equals(ws) || "manual".equals(ws)) ? ws : "";
            this.pyqYearsUsed = pyqYearsUsed != null ? pyqYearsUsed.trim() : "";
            this.recommendedQuestions = recommendedQuestions > 0 ? recommendedQuestions : 25;
        }

        public String getDifficultyDisplayLabel() {
            String formatted = formatDifficultyLabel(difficultyOverride);
            return !formatted.isEmpty() ? formatted : "Inherit";
        }

        public String getWeightSourceLabel() {
            if ("official_blueprint".equals(weightSource)) return "Official Blueprint";
            if ("pyq_trend".equals(weightSource)) {
                return pyqYearsUsed.isEmpty() ? "PYQ Trend" : ("PYQ Trend (" + pyqYearsUsed + ")");
            }
            if ("manual".equals(weightSource)) return "Manual";
            return "";
        }
    }

    public static final class AiSyllabusUnit {
        public final String id;
        public final String text;

        public AiSyllabusUnit(String id, String text) {
            this.id = id != null ? id.trim() : "";
            this.text = text != null ? text.trim() : "";
        }

        public static List<AiSyllabusUnit> parseList(@Nullable JSONArray arr) {
            List<AiSyllabusUnit> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = EveAdminSystemModels.clean(o, "id", "U" + (i + 1));
                String text = EveAdminSystemModels.clean(o, "text", "");
                if (!text.isEmpty()) out.add(new AiSyllabusUnit(id, text));
            }
            return out;
        }
    }

    public static final class AiSyllabusFetchResult {
        public final String examId;
        public final String officialSyllabusUrl;
        public final String fileName;
        public final long fileSizeBytes;
        public final String contentKind;
        public final String syllabusHash;
        public final boolean alreadyAttached;
        public final String statusMessage;
        public final String syllabusOutline;
        public final List<AiSyllabusUnit> units;
        public final int officialYear;
        public final boolean scannedOrGarbled;
        public final boolean isVerified;
        public final String verificationWarning;
        public final List<String> sourceUrls;
        public final boolean groundingUnavailable;
        public final String message;
        public final String modelUsed;
        public final boolean cached;

        public AiSyllabusFetchResult(
                String examId,
                String officialSyllabusUrl,
                String fileName,
                long fileSizeBytes,
                String contentKind,
                String syllabusHash,
                boolean alreadyAttached,
                String statusMessage,
                String syllabusOutline,
                List<AiSyllabusUnit> units,
                int officialYear,
                boolean scannedOrGarbled,
                boolean isVerified,
                String verificationWarning,
                List<String> sourceUrls,
                boolean groundingUnavailable,
                String message,
                String modelUsed,
                boolean cached) {
            this.examId = examId != null ? examId : "";
            this.officialSyllabusUrl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
            this.fileName = fileName != null ? fileName.trim() : "";
            this.fileSizeBytes = Math.max(0L, fileSizeBytes);
            this.contentKind = contentKind != null ? contentKind : "pdf";
            this.syllabusHash = syllabusHash != null ? syllabusHash.trim() : "";
            this.alreadyAttached = alreadyAttached;
            this.statusMessage = statusMessage != null ? statusMessage : "";
            this.syllabusOutline = syllabusOutline != null ? syllabusOutline : "";
            this.units = units != null ? Collections.unmodifiableList(new ArrayList<>(units)) : Collections.emptyList();
            this.officialYear = Math.max(0, officialYear);
            this.scannedOrGarbled = scannedOrGarbled;
            this.isVerified = isVerified;
            this.verificationWarning = verificationWarning != null ? verificationWarning : "";
            this.sourceUrls = sourceUrls != null ? Collections.unmodifiableList(new ArrayList<>(sourceUrls)) : Collections.emptyList();
            this.groundingUnavailable = groundingUnavailable;
            this.message = message != null ? message : "";
            this.modelUsed = modelUsed != null ? modelUsed : "";
            this.cached = cached;
        }

        public static AiSyllabusFetchResult fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new AiSyllabusFetchResult("", "", "", 0L, "pdf", "", false, "", "",
                        null, 0, false, false, "", null, false, "", "", false);
            }
            List<String> urls = new ArrayList<>();
            JSONArray urlArr = o.optJSONArray("sourceUrls");
            if (urlArr != null) {
                for (int i = 0; i < urlArr.length(); i++) {
                    String u = urlArr.optString(i, "").trim();
                    if (!u.isEmpty()) urls.add(u);
                }
            }
            String ver = EveAdminSystemModels.clean(o, "verificationStatus", "unverified");
            return new AiSyllabusFetchResult(
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "officialSyllabusUrl", ""),
                    EveAdminSystemModels.clean(o, "fileName", ""),
                    o.optLong("fileSizeBytes", 0L),
                    EveAdminSystemModels.clean(o, "contentKind", "pdf"),
                    EveAdminSystemModels.clean(o, "syllabusHash", ""),
                    o.optBoolean("alreadyAttached", false),
                    EveAdminSystemModels.clean(o, "statusMessage", ""),
                    EveAdminSystemModels.clean(o, "syllabusOutline", ""),
                    AiSyllabusUnit.parseList(o.optJSONArray("units")),
                    o.isNull("officialYear") ? 0 : Math.max(0, o.optInt("officialYear", 0)),
                    o.optBoolean("scannedOrGarbled", false),
                    "verified".equalsIgnoreCase(ver),
                    EveAdminSystemModels.clean(o, "verificationWarning", ""),
                    urls,
                    o.optBoolean("groundingUnavailable", false),
                    EveAdminSystemModels.clean(o, "message", ""),
                    EveAdminSystemModels.clean(o, "modelUsed", ""),
                    o.optBoolean("cached", false));
        }
    }

    public static final class AiSyllabusAttachResult {
        public final String examId;
        public final String officialSyllabusUrl;
        public final String syllabusUrl;
        public final String syllabusFileName;
        public final String syllabusHash;
        public final long syllabusSizeBytes;
        public final boolean uploadedNewPdf;
        public final boolean alreadyAttached;

        public AiSyllabusAttachResult(
                String examId,
                String officialSyllabusUrl,
                String syllabusUrl,
                String syllabusFileName,
                String syllabusHash,
                long syllabusSizeBytes,
                boolean uploadedNewPdf,
                boolean alreadyAttached) {
            this.examId = examId != null ? examId : "";
            this.officialSyllabusUrl = officialSyllabusUrl != null ? officialSyllabusUrl : "";
            this.syllabusUrl = syllabusUrl != null ? syllabusUrl : "";
            this.syllabusFileName = syllabusFileName != null ? syllabusFileName : "";
            this.syllabusHash = syllabusHash != null ? syllabusHash : "";
            this.syllabusSizeBytes = Math.max(0L, syllabusSizeBytes);
            this.uploadedNewPdf = uploadedNewPdf;
            this.alreadyAttached = alreadyAttached;
        }

        public static AiSyllabusAttachResult fromJson(@Nullable JSONObject o) {
            if (o == null) return new AiSyllabusAttachResult("", "", "", "", "", 0L, false, false);
            return new AiSyllabusAttachResult(
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "officialSyllabusUrl", ""),
                    EveAdminSystemModels.clean(o, "syllabusUrl", ""),
                    EveAdminSystemModels.clean(o, "syllabusFileName", ""),
                    EveAdminSystemModels.clean(o, "syllabusHash", ""),
                    o.optLong("syllabusSizeBytes", 0L),
                    o.optBoolean("uploadedNewPdf", false),
                    o.optBoolean("alreadyAttached", false));
        }
    }

    public static final class AiTopicCluster {
        public final String title;
        public final String unitName;
        public final List<String> unitIds;
        public final List<String> subtopics;
        public final int weight;
        public final String weightSource;
        public final String pyqYearsUsed;
        public final int recommendedQuestions;
        public final boolean wasAutoSplit;

        public AiTopicCluster(
                String title,
                String unitName,
                List<String> unitIds,
                List<String> subtopics,
                int weight,
                String weightSource,
                String pyqYearsUsed,
                int recommendedQuestions,
                boolean wasAutoSplit) {
            this.title = title != null ? title.trim() : "";
            this.unitName = unitName != null ? unitName.trim() : "";
            this.unitIds = unitIds != null ? Collections.unmodifiableList(new ArrayList<>(unitIds)) : Collections.emptyList();
            this.subtopics = subtopics != null ? Collections.unmodifiableList(new ArrayList<>(subtopics)) : Collections.emptyList();
            this.weight = Math.max(0, Math.min(100, weight));
            this.weightSource = weightSource != null ? weightSource.trim() : "official_blueprint";
            this.pyqYearsUsed = pyqYearsUsed != null ? pyqYearsUsed.trim() : "";
            this.recommendedQuestions = recommendedQuestions > 0 ? recommendedQuestions : 25;
            this.wasAutoSplit = wasAutoSplit;
        }

        public String getSourceBadgeLabel() {
            if ("pyq_trend".equalsIgnoreCase(weightSource)) {
                return pyqYearsUsed.isEmpty() ? "PYQ Trend" : ("PYQ Trend (" + pyqYearsUsed + ")");
            }
            return "Official Blueprint";
        }

        public static List<AiTopicCluster> parseList(@Nullable JSONArray arr) {
            List<AiTopicCluster> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String title = EveAdminSystemModels.clean(o, "title", "");
                if (title.isEmpty()) continue;
                List<String> uids = new ArrayList<>();
                JSONArray uArr = o.optJSONArray("unitIds");
                if (uArr != null) {
                    for (int j = 0; j < uArr.length(); j++) {
                        String u = uArr.optString(j, "").trim();
                        if (!u.isEmpty()) uids.add(u);
                    }
                }
                List<String> subs = new ArrayList<>();
                JSONArray sArr = o.optJSONArray("subtopics");
                if (sArr != null) {
                    for (int j = 0; j < sArr.length(); j++) {
                        String s = sArr.optString(j, "").trim();
                        if (!s.isEmpty()) subs.add(s);
                    }
                }
                out.add(new AiTopicCluster(
                        title,
                        EveAdminSystemModels.clean(o, "unitName", ""),
                        uids,
                        subs,
                        o.optInt("weight", 0),
                        EveAdminSystemModels.clean(o, "weightSource", "official_blueprint"),
                        EveAdminSystemModels.clean(o, "pyqYearsUsed", ""),
                        o.optInt("recommendedQuestions", 25),
                        o.optBoolean("wasAutoSplit", false)));
            }
            return out;
        }
    }

    public static final class AiSyllabusTopicsPreview {
        public final String examId;
        public final List<AiTopicCluster> clusters;
        public final int totalWeight;
        public final List<AiSyllabusUnit> units;
        public final List<AiSyllabusUnit> unmappedUnits;
        public final boolean isVerified;
        public final String verificationWarning;
        public final boolean scannedOrGarbled;
        public final String modelUsed;
        public final boolean cached;

        public AiSyllabusTopicsPreview(
                String examId,
                List<AiTopicCluster> clusters,
                int totalWeight,
                List<AiSyllabusUnit> units,
                List<AiSyllabusUnit> unmappedUnits,
                boolean isVerified,
                String verificationWarning,
                boolean scannedOrGarbled,
                String modelUsed,
                boolean cached) {
            this.examId = examId != null ? examId : "";
            this.clusters = clusters != null ? Collections.unmodifiableList(new ArrayList<>(clusters)) : Collections.emptyList();
            this.totalWeight = totalWeight;
            this.units = units != null ? Collections.unmodifiableList(new ArrayList<>(units)) : Collections.emptyList();
            this.unmappedUnits = unmappedUnits != null ? Collections.unmodifiableList(new ArrayList<>(unmappedUnits)) : Collections.emptyList();
            this.isVerified = isVerified;
            this.verificationWarning = verificationWarning != null ? verificationWarning : "";
            this.scannedOrGarbled = scannedOrGarbled;
            this.modelUsed = modelUsed != null ? modelUsed : "";
            this.cached = cached;
        }

        public static AiSyllabusTopicsPreview fromJson(@Nullable JSONObject o) {
            if (o == null) {
                return new AiSyllabusTopicsPreview("", null, 0, null, null, false, "", false, "", false);
            }
            String ver = EveAdminSystemModels.clean(o, "verificationStatus", "unverified");
            return new AiSyllabusTopicsPreview(
                    EveAdminSystemModels.clean(o, "examId", ""),
                    AiTopicCluster.parseList(o.optJSONArray("clusters")),
                    o.optInt("totalWeight", 0),
                    AiSyllabusUnit.parseList(o.optJSONArray("units")),
                    AiSyllabusUnit.parseList(o.optJSONArray("unmappedUnits")),
                    "verified".equalsIgnoreCase(ver),
                    EveAdminSystemModels.clean(o, "verificationWarning", ""),
                    o.optBoolean("scannedOrGarbled", false),
                    EveAdminSystemModels.clean(o, "modelUsed", ""),
                    o.optBoolean("cached", false));
        }
    }

    public static final class AiSyllabusTopicsApplyResult {
        public final int totalWeight;
        public final int createdCount;
        public final int updatedCount;
        public final boolean attachedSyllabus;

        public AiSyllabusTopicsApplyResult(int totalWeight, int createdCount, int updatedCount, boolean attachedSyllabus) {
            this.totalWeight = totalWeight;
            this.createdCount = createdCount;
            this.updatedCount = updatedCount;
            this.attachedSyllabus = attachedSyllabus;
        }

        public static AiSyllabusTopicsApplyResult fromJson(@Nullable JSONObject o) {
            if (o == null) return new AiSyllabusTopicsApplyResult(0, 0, 0, false);
            return new AiSyllabusTopicsApplyResult(
                    o.optInt("totalWeight", 0),
                    o.optInt("createdCount", 0),
                    o.optInt("updatedCount", 0),
                    o.optBoolean("attachedSyllabus", false));
        }
    }

    public static String formatDifficultyLabel(@Nullable String raw) {
        if (raw == null) return "";
        String d = raw.trim().toLowerCase(Locale.US);
        if ("easy".equals(d)) return "Easy";
        if ("medium".equals(d)) return "Medium";
        if ("hard".equals(d)) return "Hard";
        if ("extra_hard".equals(d)) return "Extreme";
        if ("mixed".equals(d)) return "Mixed";
        if ("random".equals(d)) return "Random";
        if ("adaptive".equals(d)) return "Performance-Guided";
        return "";
    }

    public static final class ExamHealthSummary {
        public final String examId;
        public final int bankSize;
        public final int totalTopics;
        public final int coveredTopics;
        public final int topicCoveragePct;
        public final String weakestTopicId;
        public final String weakestTopicTitle;
        public final double weakestTopicAvgPct;
        public final int weakestTopicAttempts;
        public final long nextFullRunAtMs;
        public final long nextTopicRunAtMs;
        public final int consecutiveFailures;
        public final int topicConsecutiveFailures;
        public final boolean autoPaused;
        public final boolean topicAutoPaused;
        public final long lastTestUploadAtMs;
        public final int pendingReviewCount;

        public ExamHealthSummary(
                String examId,
                int bankSize,
                int totalTopics,
                int coveredTopics,
                int topicCoveragePct,
                String weakestTopicId,
                String weakestTopicTitle,
                double weakestTopicAvgPct,
                int weakestTopicAttempts,
                long nextFullRunAtMs,
                long nextTopicRunAtMs,
                int consecutiveFailures,
                int topicConsecutiveFailures,
                boolean autoPaused,
                boolean topicAutoPaused) {
            this(examId, bankSize, totalTopics, coveredTopics, topicCoveragePct,
                    weakestTopicId, weakestTopicTitle, weakestTopicAvgPct, weakestTopicAttempts,
                    nextFullRunAtMs, nextTopicRunAtMs, consecutiveFailures, topicConsecutiveFailures,
                    autoPaused, topicAutoPaused, 0L, 0);
        }

        public ExamHealthSummary(
                String examId,
                int bankSize,
                int totalTopics,
                int coveredTopics,
                int topicCoveragePct,
                String weakestTopicId,
                String weakestTopicTitle,
                double weakestTopicAvgPct,
                int weakestTopicAttempts,
                long nextFullRunAtMs,
                long nextTopicRunAtMs,
                int consecutiveFailures,
                int topicConsecutiveFailures,
                boolean autoPaused,
                boolean topicAutoPaused,
                long lastTestUploadAtMs,
                int pendingReviewCount) {
            this.examId = examId != null ? examId : "";
            this.bankSize = Math.max(0, bankSize);
            this.totalTopics = Math.max(0, totalTopics);
            this.coveredTopics = Math.max(0, coveredTopics);
            this.topicCoveragePct = Math.max(0, Math.min(100, topicCoveragePct));
            this.weakestTopicId = weakestTopicId != null ? weakestTopicId : "";
            this.weakestTopicTitle = weakestTopicTitle != null ? weakestTopicTitle : "";
            this.weakestTopicAvgPct = weakestTopicAvgPct;
            this.weakestTopicAttempts = Math.max(0, weakestTopicAttempts);
            this.nextFullRunAtMs = Math.max(0L, nextFullRunAtMs);
            this.nextTopicRunAtMs = Math.max(0L, nextTopicRunAtMs);
            this.consecutiveFailures = Math.max(0, consecutiveFailures);
            this.topicConsecutiveFailures = Math.max(0, topicConsecutiveFailures);
            this.autoPaused = autoPaused;
            this.topicAutoPaused = topicAutoPaused;
            this.lastTestUploadAtMs = Math.max(0L, lastTestUploadAtMs);
            this.pendingReviewCount = Math.max(0, pendingReviewCount);
        }
    }

    public static final class DuplicatePairItem {
        public final String questionId;
        public final String duplicateOfId;
        public final double similarityScore;
        public final String sourceType;
        public final String questionText;
        public final String matchedQuestionText;
        public final String topic;
        public final String depthLevel;

        public DuplicatePairItem(
                String questionId,
                String duplicateOfId,
                double similarityScore,
                String sourceType,
                String questionText,
                String matchedQuestionText,
                String topic,
                String depthLevel) {
            this.questionId = questionId != null ? questionId : "";
            this.duplicateOfId = duplicateOfId != null ? duplicateOfId : "";
            this.similarityScore = Math.max(0.0, Math.min(1.0, similarityScore));
            this.sourceType = sourceType != null ? sourceType : "bank";
            this.questionText = questionText != null ? questionText : "";
            this.matchedQuestionText = matchedQuestionText != null ? matchedQuestionText : "";
            this.topic = topic != null ? topic : "";
            this.depthLevel = depthLevel != null && !depthLevel.isEmpty() ? depthLevel : "standard";
        }
    }

    public static final class QuestionFreshnessSummary {
        public final String examId;
        public final int totalQuestions;
        public final int uniqueCount;
        public final double uniquenessPct;
        public final int duplicateCount;
        public final int twistedCount;
        public final int deepCount;
        public final List<DuplicatePairItem> duplicatePairs;

        public QuestionFreshnessSummary(
                String examId,
                int totalQuestions,
                int uniqueCount,
                double uniquenessPct,
                int duplicateCount,
                int twistedCount,
                int deepCount,
                List<DuplicatePairItem> duplicatePairs) {
            this.examId = examId != null ? examId : "";
            this.totalQuestions = Math.max(0, totalQuestions);
            this.uniqueCount = Math.max(0, uniqueCount);
            this.uniquenessPct = Math.max(0.0, Math.min(100.0, uniquenessPct));
            this.duplicateCount = Math.max(0, duplicateCount);
            this.twistedCount = Math.max(0, twistedCount);
            this.deepCount = Math.max(0, deepCount);
            this.duplicatePairs = duplicatePairs != null
                    ? Collections.unmodifiableList(new ArrayList<>(duplicatePairs))
                    : Collections.emptyList();
        }
    }

    public static final class FailedGenerationItem {
        public final String id;
        public final String examId;
        public final String examName;
        public final String errorMessage;
        public final String source;
        public final int questionCount;
        public final long timestampMs;

        public FailedGenerationItem(
                String id,
                String examId,
                String examName,
                String errorMessage,
                String source,
                int questionCount,
                long timestampMs) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "Exam";
            this.errorMessage = errorMessage != null && !errorMessage.isEmpty() ? errorMessage : "Generation failed";
            this.source = source != null ? source : "manual";
            this.questionCount = Math.max(0, questionCount);
            this.timestampMs = Math.max(0L, timestampMs);
        }

        public static List<FailedGenerationItem> parseList(JSONArray arr) {
            return EveAdminExamModels.parseFailedGenerationList(arr);
        }
    }

    public static final class AdminQuestionItem {
        public final String id;
        public final String examId;
        public final String questionText;
        public final String optionA;
        public final String optionB;
        public final String optionC;
        public final String optionD;
        public final String correctAnswer;
        public final String explanation;
        public final String topic;
        public final boolean isPyq;
        public final int pyqYear;
        public final String pyqPaper;
        public final String questionTextHi;
        public final String optionAHi;
        public final String optionBHi;
        public final String optionCHi;
        public final String optionDHi;
        public final String explanationHi;
        public final boolean isFlagged;
        public final int flagCount;

        public AdminQuestionItem(
                String id,
                String examId,
                String questionText,
                String optionA,
                String optionB,
                String optionC,
                String optionD,
                String correctAnswer,
                String explanation,
                String topic) {
            this(id, examId, questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic,
                    false, 0, "", "", "", "", "", "", "", false, 0);
        }

        public AdminQuestionItem(
                String id,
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
                String explanationHi,
                boolean isFlagged,
                int flagCount) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.questionText = questionText != null ? questionText : "";
            this.optionA = optionA != null ? optionA : "";
            this.optionB = optionB != null ? optionB : "";
            this.optionC = optionC != null ? optionC : "";
            this.optionD = optionD != null ? optionD : "";
            this.correctAnswer = correctAnswer != null ? correctAnswer : "";
            this.explanation = explanation != null ? explanation : "";
            this.topic = topic != null ? topic : "";
            this.isPyq = isPyq;
            this.pyqYear = Math.max(0, pyqYear);
            this.pyqPaper = pyqPaper != null ? pyqPaper : "";
            this.questionTextHi = questionTextHi != null ? questionTextHi : "";
            this.optionAHi = optionAHi != null ? optionAHi : "";
            this.optionBHi = optionBHi != null ? optionBHi : "";
            this.optionCHi = optionCHi != null ? optionCHi : "";
            this.optionDHi = optionDHi != null ? optionDHi : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.isFlagged = isFlagged || flagCount > 0;
            this.flagCount = Math.max(0, flagCount);
        }

        public boolean hasHindiTranslation() {
            return !questionTextHi.trim().isEmpty()
                    || !optionAHi.trim().isEmpty()
                    || !optionBHi.trim().isEmpty()
                    || !optionCHi.trim().isEmpty()
                    || !optionDHi.trim().isEmpty();
        }

        public boolean hasEnglishText() {
            return !questionText.trim().isEmpty();
        }

        public String languageBadge() {
            boolean hasHi = hasHindiTranslation();
            boolean hasEn = hasEnglishText();
            if (hasHi && hasEn) return "EN+HI";
            if (hasHi) return "HI";
            return "EN";
        }

        public static List<AdminQuestionItem> parseList(JSONArray arr) {
            return EveAdminExamModels.parseQuestionList(arr);
        }
    }

    public static final class AdminStudentItem {
        public final String id;
        public final String eveId;
        public final String email;
        public final String displayName;
        public final String category;
        public final long lastActive;
        public final boolean disabled;
        public final String username;
        public final String phone;
        public final String bio;
        public final String photoUrl;
        public final String dob;
        public final String maskedPhone;
        public final boolean hasPhone;
        public final Boolean pwd;
        public final String appVersion;
        public final String adminNote;
        public final String suspensionReason;
        public final long createdAt;
        public final boolean isPremium;
        public final boolean isOnline;
        public final String premiumStatus;
        public final long premiumExpiresAt;
        public final boolean premiumIsLifetime;
        public final String premiumPlanName;
        public final FcmTokenStatus fcmTokenStatus;
        public final List<ExamAttemptsUsedItem> attemptsUsedByExam;
        public final List<EntitlementHistoryItem> entitlementHistory;
        public final StudentDetailStats detailStats;
        public final List<StudentAttemptItem> detailAttempts;

        public AdminStudentItem(
                String id,
                String eveId,
                String email,
                String displayName,
                String category,
                long lastActive,
                boolean disabled) {
            this(id, eveId, email, displayName, category, lastActive, disabled, "", "", "", "", "", 0L, false, false);
        }

        public AdminStudentItem(
                String id,
                String eveId,
                String email,
                String displayName,
                String category,
                long lastActive,
                boolean disabled,
                String username,
                String phone,
                String bio,
                String photoUrl,
                String dob,
                long createdAt) {
            this(id, eveId, email, displayName, category, lastActive, disabled,
                    username, phone, bio, photoUrl, dob, createdAt, false, false);
        }

        public AdminStudentItem(
                String id,
                String eveId,
                String email,
                String displayName,
                String category,
                long lastActive,
                boolean disabled,
                String username,
                String phone,
                String bio,
                String photoUrl,
                String dob,
                long createdAt,
                boolean isPremium,
                boolean isOnline) {
            this(id, eveId, email, displayName, category, lastActive, disabled,
                    username, phone, bio, photoUrl, dob, createdAt, isPremium, isOnline,
                    isPremium ? "ACTIVE" : "NONE", 0L, false, "");
        }

        public AdminStudentItem(
                String id,
                String eveId,
                String email,
                String displayName,
                String category,
                long lastActive,
                boolean disabled,
                String username,
                String phone,
                String bio,
                String photoUrl,
                String dob,
                long createdAt,
                boolean isPremium,
                boolean isOnline,
                String premiumStatus,
                long premiumExpiresAt,
                boolean premiumIsLifetime,
                String premiumPlanName) {
            this(id, eveId, email, displayName, category, null, lastActive, disabled, "",
                    username, phone, phone != null && !phone.trim().isEmpty(),
                    bio, photoUrl, dob, "", "", createdAt, isPremium, isOnline,
                    premiumStatus, premiumExpiresAt, premiumIsLifetime, premiumPlanName,
                    null, null, null, null, null);
        }

        public AdminStudentItem(
                String id,
                String eveId,
                String email,
                String displayName,
                String category,
                Boolean pwd,
                long lastActive,
                boolean disabled,
                String suspensionReason,
                String username,
                String maskedPhone,
                boolean hasPhone,
                String bio,
                String photoUrl,
                String dob,
                String appVersion,
                String adminNote,
                long createdAt,
                boolean isPremium,
                boolean isOnline,
                String premiumStatus,
                long premiumExpiresAt,
                boolean premiumIsLifetime,
                String premiumPlanName,
                FcmTokenStatus fcmTokenStatus,
                List<ExamAttemptsUsedItem> attemptsUsedByExam,
                List<EntitlementHistoryItem> entitlementHistory,
                StudentDetailStats detailStats,
                List<StudentAttemptItem> detailAttempts) {
            this.id = id != null ? id : "";
            this.eveId = eveId != null ? eveId : "";
            this.email = email != null ? email : "";
            this.displayName = displayName != null && !displayName.isEmpty() ? displayName : "Student";
            this.category = category != null && !category.trim().isEmpty()
                    ? org.telegram.ui.eve.auth.EveUserProfile.normalizeCategory(category)
                    : "Not set";
            this.pwd = pwd;
            this.lastActive = lastActive;
            this.disabled = disabled;
            this.suspensionReason = suspensionReason != null ? suspensionReason.trim() : "";
            this.username = username != null ? username.trim() : "";
            this.maskedPhone = maskedPhone != null ? maskedPhone.trim() : "";
            this.hasPhone = hasPhone || !this.maskedPhone.isEmpty();
            this.phone = this.maskedPhone;
            this.bio = bio != null ? bio.trim() : "";
            this.photoUrl = photoUrl != null ? photoUrl.trim() : "";
            this.dob = dob != null ? dob.trim() : "";
            this.appVersion = appVersion != null ? appVersion.trim() : "";
            this.adminNote = adminNote != null ? adminNote.trim() : "";
            this.createdAt = createdAt;
            this.isPremium = isPremium;
            this.isOnline = isOnline;
            this.premiumStatus = premiumStatus != null && !premiumStatus.isEmpty() ? premiumStatus : (isPremium ? "ACTIVE" : "NONE");
            this.premiumExpiresAt = Math.max(0L, premiumExpiresAt);
            this.premiumIsLifetime = premiumIsLifetime;
            this.premiumPlanName = premiumPlanName != null ? premiumPlanName : "";
            this.fcmTokenStatus = fcmTokenStatus;
            this.attemptsUsedByExam = attemptsUsedByExam != null ? attemptsUsedByExam : Collections.emptyList();
            this.entitlementHistory = entitlementHistory != null ? entitlementHistory : Collections.emptyList();
            this.detailStats = detailStats;
            this.detailAttempts = detailAttempts != null ? detailAttempts : Collections.emptyList();
        }

        public AdminStudentItem withDisabled(boolean nextDisabled) {
            return withDisabled(nextDisabled, nextDisabled ? suspensionReason : "");
        }

        public AdminStudentItem withDisabled(boolean nextDisabled, String nextReason) {
            return new AdminStudentItem(
                    id, eveId, email, displayName, category, pwd, lastActive, nextDisabled,
                    nextDisabled ? nextReason : "",
                    username, maskedPhone, hasPhone, bio, photoUrl, dob, appVersion, adminNote, createdAt,
                    isPremium, nextDisabled ? false : isOnline,
                    premiumStatus, premiumExpiresAt, premiumIsLifetime, premiumPlanName,
                    fcmTokenStatus, attemptsUsedByExam, entitlementHistory, detailStats, detailAttempts);
        }

        public AdminStudentItem withOnline(boolean nextOnline) {
            return new AdminStudentItem(
                    id, eveId, email, displayName, category, pwd, lastActive, disabled, suspensionReason,
                    username, maskedPhone, hasPhone, bio, photoUrl, dob, appVersion, adminNote, createdAt,
                    isPremium, nextOnline,
                    premiumStatus, premiumExpiresAt, premiumIsLifetime, premiumPlanName,
                    fcmTokenStatus, attemptsUsedByExam, entitlementHistory, detailStats, detailAttempts);
        }

        public AdminStudentItem withAdminMeta(String nextCategory, Boolean nextPwd, String nextAdminNote) {
            return new AdminStudentItem(
                    id, eveId, email, displayName, nextCategory, nextPwd, lastActive, disabled, suspensionReason,
                    username, maskedPhone, hasPhone, bio, photoUrl, dob, appVersion, nextAdminNote, createdAt,
                    isPremium, isOnline,
                    premiumStatus, premiumExpiresAt, premiumIsLifetime, premiumPlanName,
                    fcmTokenStatus, attemptsUsedByExam, entitlementHistory, detailStats, detailAttempts);
        }

        public AdminStudentItem withPremium(boolean nextPremium, String nextStatus, long nextExpiresAt, boolean nextLifetime, String nextPlan) {
            return new AdminStudentItem(
                    id, eveId, email, displayName, category, pwd, lastActive, disabled, suspensionReason,
                    username, maskedPhone, hasPhone, bio, photoUrl, dob, appVersion, adminNote, createdAt,
                    nextPremium, isOnline,
                    nextStatus, nextExpiresAt, nextLifetime, nextPlan,
                    fcmTokenStatus, attemptsUsedByExam, entitlementHistory, detailStats, detailAttempts);
        }

        public static List<AdminStudentItem> parseList(JSONArray arr) {
            return EveAdminUserModels.parseStudentList(arr);
        }
    }

    public static final class FcmTokenStatus {
        public final boolean tokenRegistered;
        public final long tokenUpdatedAt;
        public final long lastFcmAcceptedAt;
        public final boolean tokenInvalid;
        public final String lastPushError;

        public FcmTokenStatus(boolean tokenRegistered, long tokenUpdatedAt, long lastFcmAcceptedAt, boolean tokenInvalid, String lastPushError) {
            this.tokenRegistered = tokenRegistered;
            this.tokenUpdatedAt = tokenUpdatedAt;
            this.lastFcmAcceptedAt = lastFcmAcceptedAt;
            this.tokenInvalid = tokenInvalid;
            this.lastPushError = lastPushError != null ? lastPushError : "";
        }

        public String getDisplayLabel() {
            if (!tokenRegistered) {
                return "No Token Registered";
            }
            if (tokenInvalid) {
                return !lastPushError.isEmpty() ? "Invalid (" + lastPushError + ")" : "Invalid / Unregistered";
            }
            if (lastFcmAcceptedAt > 0L) {
                return "FCM Accepted (" + EveAdminUiChrome.formatDate(lastFcmAcceptedAt) + ")";
            }
            return "Token Registered (No Push Sent Yet)";
        }
    }

    public static final class ExamAttemptsUsedItem {
        public final String examId;
        public final String examName;
        public final int totalUsed;
        public final int usedSinceReset;
        public final boolean locked;
        public final int bonusRemaining;

        public ExamAttemptsUsedItem(String examId, String examName, int totalUsed, int usedSinceReset, boolean locked, int bonusRemaining) {
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.totalUsed = Math.max(0, totalUsed);
            this.usedSinceReset = Math.max(0, usedSinceReset);
            this.locked = locked;
            this.bonusRemaining = Math.max(0, bonusRemaining);
        }
    }

    public static final class EntitlementHistoryItem {
        public final String id;
        public final String action;
        public final String planName;
        public final int durationDays;
        public final boolean isLifetime;
        public final long previousExpiresAt;
        public final long newExpiresAt;
        public final String batchId;
        public final String actorEmail;
        public final String reason;
        public final long createdAt;

        public EntitlementHistoryItem(String id, String action, String planName, int durationDays, boolean isLifetime,
                                      long previousExpiresAt, long newExpiresAt, String batchId, String actorEmail, String reason, long createdAt) {
            this.id = id != null ? id : "";
            this.action = action != null ? action : "";
            this.planName = planName != null ? planName : "";
            this.durationDays = durationDays;
            this.isLifetime = isLifetime;
            this.previousExpiresAt = previousExpiresAt;
            this.newExpiresAt = newExpiresAt;
            this.batchId = batchId != null ? batchId : "";
            this.actorEmail = actorEmail != null ? actorEmail : "";
            this.reason = reason != null ? reason : "";
            this.createdAt = createdAt;
        }
    }

    public static final class StudentDetailStats {
        public final int totalAttempts;
        public final int completedCount;
        public final double avgScore;
        public final int lockedCount;

        public StudentDetailStats(int totalAttempts, int completedCount, double avgScore, int lockedCount) {
            this.totalAttempts = Math.max(0, totalAttempts);
            this.completedCount = Math.max(0, completedCount);
            this.avgScore = avgScore;
            this.lockedCount = Math.max(0, lockedCount);
        }
    }

    public static final class StudentsPresenceResult {
        public final Set<String> onlineIds;
        public final int totalCount;
        public final int onlineCount;
        public final int premiumCount;
        public final int bannedCount;

        public StudentsPresenceResult(Set<String> onlineIds, int totalCount, int onlineCount, int premiumCount, int bannedCount) {
            this.onlineIds = onlineIds != null ? onlineIds : Collections.emptySet();
            this.totalCount = Math.max(0, totalCount);
            this.onlineCount = Math.max(0, onlineCount);
            this.premiumCount = Math.max(0, premiumCount);
            this.bannedCount = Math.max(0, bannedCount);
        }
    }

    public static final class BulkPreviewItem {
        public final String userId;
        public final String displayName;
        public final boolean eligible;
        public final String skipReason;
        public final long previousExpiresAt;
        public final long newExpiresAt;
        public final boolean previousLifetime;
        public final boolean newLifetime;
        public final int lockCount;

        public BulkPreviewItem(String userId, String displayName, boolean eligible, String skipReason,
                               long previousExpiresAt, long newExpiresAt, boolean previousLifetime, boolean newLifetime, int lockCount) {
            this.userId = userId != null ? userId : "";
            this.displayName = displayName != null ? displayName : "";
            this.eligible = eligible;
            this.skipReason = skipReason != null ? skipReason : "";
            this.previousExpiresAt = previousExpiresAt;
            this.newExpiresAt = newExpiresAt;
            this.previousLifetime = previousLifetime;
            this.newLifetime = newLifetime;
            this.lockCount = lockCount;
        }
    }

    public static final class BulkPreviewResult {
        public final String previewId;
        public final long expiresAt;
        public final String action;
        public final int totalRequested;
        public final int eligibleCount;
        public final int skippedCount;
        public final boolean notifyDefault;
        public final String notifyTitle;
        public final String notifyMessage;
        public final List<BulkPreviewItem> items;

        public BulkPreviewResult(String previewId, long expiresAt, String action, int totalRequested, int eligibleCount,
                                 int skippedCount, boolean notifyDefault, String notifyTitle, String notifyMessage, List<BulkPreviewItem> items) {
            this.previewId = previewId != null ? previewId : "";
            this.expiresAt = expiresAt;
            this.action = action != null ? action : "";
            this.totalRequested = totalRequested;
            this.eligibleCount = eligibleCount;
            this.skippedCount = skippedCount;
            this.notifyDefault = notifyDefault;
            this.notifyTitle = notifyTitle != null ? notifyTitle : "";
            this.notifyMessage = notifyMessage != null ? notifyMessage : "";
            this.items = items != null ? items : Collections.emptyList();
        }
    }

    public static final class BulkExecuteResult {
        public final String batchId;
        public final String action;
        public final long undoExpiresAt;
        public final boolean deduplicated;
        public final int requestedCount;
        public final int appliedCount;
        public final int skippedCount;
        public final int failedCount;
        public final List<String> pushPendingIds;
        public final String notifyTitle;
        public final String notifyMessage;

        public BulkExecuteResult(String batchId, String action, long undoExpiresAt, boolean deduplicated,
                                 int requestedCount, int appliedCount, int skippedCount, int failedCount,
                                 List<String> pushPendingIds, String notifyTitle, String notifyMessage) {
            this.batchId = batchId != null ? batchId : "";
            this.action = action != null ? action : "";
            this.undoExpiresAt = undoExpiresAt;
            this.deduplicated = deduplicated;
            this.requestedCount = requestedCount;
            this.appliedCount = appliedCount;
            this.skippedCount = skippedCount;
            this.failedCount = failedCount;
            this.pushPendingIds = pushPendingIds != null ? pushPendingIds : Collections.emptyList();
            this.notifyTitle = notifyTitle != null ? notifyTitle : "";
            this.notifyMessage = notifyMessage != null ? notifyMessage : "";
        }
    }

    public static final class BulkPushChunkResult {
        public final String batchId;
        public final int attempted;
        public final int sent;
        public final int failed;

        public BulkPushChunkResult(String batchId, int attempted, int sent, int failed) {
            this.batchId = batchId != null ? batchId : "";
            this.attempted = attempted;
            this.sent = sent;
            this.failed = failed;
        }
    }

    public static final class BulkUndoResult {
        public final String batchId;
        public final int undoneCount;
        public final int skippedCount;

        public BulkUndoResult(String batchId, int undoneCount, int skippedCount) {
            this.batchId = batchId != null ? batchId : "";
            this.undoneCount = undoneCount;
            this.skippedCount = skippedCount;
        }
    }

    public static final class StudentAttemptItem {
        public final String id;
        public final String examId;
        public final String examName;
        public final double score;
        public final int total;
        public final int correct;
        public final int wrong;
        public final long timestamp;

        public StudentAttemptItem(String id, String examName, double score, int total, int correct, int wrong, long timestamp) {
            this(id, "", examName, score, total, correct, wrong, timestamp);
        }

        public StudentAttemptItem(String id, String examId, String examName, double score, int total, int correct, int wrong, long timestamp) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "Mock Test";
            this.score = score;
            this.total = total;
            this.correct = correct;
            this.wrong = wrong;
            this.timestamp = timestamp;
        }

        public static List<StudentAttemptItem> parseList(JSONArray arr) {
            return EveAdminUserModels.parseStudentAttemptList(arr);
        }
    }

    public static final class PremiumConfigModel {
        public final boolean isEnabled;
        public final String planName;
        public final int priceInr;
        public final String currency;
        public final int durationDays;
        public final boolean isLifetime;
        public final String description;
        public final List<String> benefits;
        public final boolean qrEnabled;
        public final boolean upiEnabled;
        public final int sessionExpiryMinutes;
        public final String merchantVpa;
        public final String merchantName;

        public PremiumConfigModel(
                boolean isEnabled,
                String planName,
                int priceInr,
                String currency,
                int durationDays,
                boolean isLifetime,
                String description,
                List<String> benefits,
                boolean qrEnabled,
                boolean upiEnabled,
                int sessionExpiryMinutes,
                String merchantVpa,
                String merchantName) {
            this.isEnabled = isEnabled;
            this.planName = planName != null && !planName.trim().isEmpty() ? planName.trim() : "EVE Premium";
            this.priceInr = Math.max(1, priceInr);
            this.currency = currency != null && !currency.trim().isEmpty() ? currency.trim().toUpperCase(Locale.US) : "INR";
            this.durationDays = Math.max(1, durationDays);
            this.isLifetime = isLifetime;
            this.description = description != null ? description.trim() : "";
            this.benefits = benefits != null ? new ArrayList<>(benefits) : new ArrayList<>();
            this.qrEnabled = qrEnabled;
            this.upiEnabled = upiEnabled;
            this.sessionExpiryMinutes = Math.max(1, sessionExpiryMinutes);
            this.merchantVpa = merchantVpa != null && !merchantVpa.trim().isEmpty() ? merchantVpa.trim() : "evemocktest@upi";
            this.merchantName = merchantName != null && !merchantName.trim().isEmpty() ? merchantName.trim() : "Eve Mock Test";
        }

        public JSONObject toPutJson() {
            return EveAdminRevenueModels.premiumConfigToPutJson(this);
        }

        public static PremiumConfigModel fromJson(JSONObject data) {
            return EveAdminRevenueModels.parsePremiumConfig(data);
        }
    }

    public static final class PaymentTransactionItem {
        public final String orderId;
        public final String userEmail;
        public final String planName;
        public final int amount;
        public final String currency;
        public final int durationDays;
        public final boolean isLifetime;
        public final String paymentMethod;
        public final String providerOrderId;
        public final String providerPaymentId;
        public final String status;
        public final String failureReason;
        public final long createdAt;
        public final long expiresAt;
        public final long paidAt;

        public PaymentTransactionItem(
                String orderId,
                String userEmail,
                String planName,
                int amount,
                String currency,
                String paymentMethod,
                String status,
                long createdAt) {
            this(orderId, userEmail, planName, amount, currency, 30, false,
                    paymentMethod, "", "", status, "", createdAt, 0L, 0L);
        }

        public PaymentTransactionItem(
                String orderId,
                String userEmail,
                String planName,
                int amount,
                String currency,
                int durationDays,
                boolean isLifetime,
                String paymentMethod,
                String providerOrderId,
                String providerPaymentId,
                String status,
                String failureReason,
                long createdAt,
                long expiresAt,
                long paidAt) {
            this.orderId = orderId != null ? orderId : "";
            this.userEmail = userEmail != null ? userEmail : "";
            this.planName = planName != null ? planName : "";
            this.amount = amount;
            this.currency = currency != null ? currency : "INR";
            this.durationDays = Math.max(0, durationDays);
            this.isLifetime = isLifetime;
            this.paymentMethod = paymentMethod != null ? paymentMethod : "UPI";
            this.providerOrderId = providerOrderId != null ? providerOrderId : "";
            this.providerPaymentId = providerPaymentId != null ? providerPaymentId : "";
            this.status = status != null ? status : "PENDING";
            this.failureReason = failureReason != null ? failureReason.trim() : "";
            this.createdAt = createdAt;
            this.expiresAt = Math.max(0L, expiresAt);
            this.paidAt = Math.max(0L, paidAt);
        }

        public static List<PaymentTransactionItem> parseList(JSONArray arr) {
            return EveAdminRevenueModels.parsePaymentTransactionList(arr);
        }
    }

    public static final class TransactionReconciliation {
        public final int paid;
        public final int pending;
        public final int stalePending;
        public final int failed;
        public final int expired;
        public final int refunded;

        public TransactionReconciliation(int paid, int pending, int stalePending, int failed, int expired, int refunded) {
            this.paid = Math.max(0, paid);
            this.pending = Math.max(0, pending);
            this.stalePending = Math.max(0, stalePending);
            this.failed = Math.max(0, failed);
            this.expired = Math.max(0, expired);
            this.refunded = Math.max(0, refunded);
        }

        public static TransactionReconciliation fromJson(JSONObject obj) {
            return EveAdminRevenueModels.parseTransactionReconciliation(obj);
        }
    }

    public static final class TransactionsResult {
        public final List<PaymentTransactionItem> transactions;
        public final TransactionReconciliation reconciliation;

        public TransactionsResult(List<PaymentTransactionItem> transactions, TransactionReconciliation reconciliation) {
            this.transactions = transactions != null ? transactions : Collections.emptyList();
            this.reconciliation = reconciliation != null
                    ? reconciliation
                    : new TransactionReconciliation(0, 0, 0, 0, 0, 0);
        }
    }

    public static final class AuditLogEntry {
        public final String id;
        public final String actionType;
        public final String description;
        public final String adminEmail;
        public final long timestamp;

        public AuditLogEntry(String id, String actionType, String description, String adminEmail, long timestamp) {
            this.id = id != null ? id : "";
            this.actionType = actionType != null ? actionType : "";
            this.description = description != null ? description : "";
            this.adminEmail = adminEmail != null ? adminEmail : "";
            this.timestamp = timestamp;
        }

        public static List<AuditLogEntry> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseAuditLogList(arr);
        }
    }

    public static final class AdminMemberItem {
        public final String email;
        public final String name;
        public final long lastActive;
        public final String addedBy;
        public final long createdAt;
        public final boolean isOwner;
        public final String customTitle;
        public final Set<String> rights;
        public final long expiresAt;
        public final boolean isSuspended;
        public final boolean isExpired;

        public AdminMemberItem(String email, boolean isOwner, String customTitle, Set<String> rights) {
            this(email, "", 0L, "", 0L, isOwner, customTitle, rights, 0L, false, false);
        }

        public AdminMemberItem(
                String email,
                String name,
                long lastActive,
                String addedBy,
                long createdAt,
                boolean isOwner,
                String customTitle,
                Set<String> rights) {
            this(email, name, lastActive, addedBy, createdAt, isOwner, customTitle, rights, 0L, false, false);
        }

        public AdminMemberItem(
                String email,
                String name,
                long lastActive,
                String addedBy,
                long createdAt,
                boolean isOwner,
                String customTitle,
                Set<String> rights,
                long expiresAt,
                boolean isSuspended,
                boolean isExpired) {
            this.email = email != null ? email : "";
            this.name = name != null ? name.trim() : "";
            this.lastActive = Math.max(0L, lastActive);
            this.addedBy = addedBy != null ? addedBy.trim() : "";
            this.createdAt = Math.max(0L, createdAt);
            this.isOwner = isOwner;
            this.customTitle = customTitle != null && !customTitle.isEmpty() ? customTitle : (isOwner ? "Owner" : "Admin");
            this.rights = rights != null ? Collections.unmodifiableSet(new HashSet<>(rights)) : Collections.emptySet();
            this.expiresAt = Math.max(0L, expiresAt);
            this.isSuspended = isSuspended;
            this.isExpired = isExpired || (this.expiresAt > 0L && System.currentTimeMillis() >= this.expiresAt);
        }

        public boolean isInactive() {
            return isSuspended || isExpired || (expiresAt > 0L && System.currentTimeMillis() >= expiresAt);
        }

        public static List<AdminMemberItem> parseList(JSONArray arr) {
            return EveAdminUserModels.parseAdminMemberList(arr);
        }
    }

    public static final class DashboardSnapshot {
        public final AdminProfile adminProfile;
        public final int totalStudents;
        public final int activeStudents;
        public final int totalExams;
        public final int publishedExams;
        public final int draftExams;
        public final int pausedExams;
        public final int archivedExams;
        public final int totalTests;
        public final int liveTests;
        public final int pendingReviewTests;
        public final int draftTests;
        public final int totalAttempts;
        public final int completedAttempts;
        public final int totalTransactions;
        public final int paidTransactions;
        public final long totalRevenueInr;
        public final int pendingTransactions;
        public final int activePremiumUsers;
        public final int pendingReports;
        public final int openReportsCount;
        public final double averageScorePct;
        public final boolean hasAppStatus;
        public final boolean appMaintenanceMode;
        public final long appMaintenanceStartedAt;
        public final long appMaintenanceEndAt;
        public final int appMinSupportedVersionCode;
        public final List<AdminExamItem> exams;
        public final List<AdminGeneratedTestItem> generatedTests;
        public final List<AuditLogEntry> recentActions;
        public final boolean isFromCache;
        public final boolean isStale;
        public final List<String> partialWarnings;
        public final long loadedAtMs;
        public final long loadDurationMs;

        public DashboardSnapshot(
                AdminProfile adminProfile,
                int totalStudents,
                int activeStudents,
                int totalExams,
                int publishedExams,
                int draftExams,
                int totalTests,
                int liveTests,
                int draftTests,
                int totalAttempts,
                int completedAttempts,
                int totalTransactions,
                int paidTransactions,
                long totalRevenueInr,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AuditLogEntry> recentActions) {
            this(adminProfile, totalStudents, activeStudents, totalExams, publishedExams, draftExams,
                    totalTests, liveTests, draftTests, totalAttempts, completedAttempts,
                    totalTransactions, paidTransactions, totalRevenueInr, 0, 0, 0, 0.0,
                    exams, generatedTests, recentActions);
        }

        public DashboardSnapshot(
                AdminProfile adminProfile,
                int totalStudents,
                int activeStudents,
                int totalExams,
                int publishedExams,
                int draftExams,
                int totalTests,
                int liveTests,
                int draftTests,
                int totalAttempts,
                int completedAttempts,
                int totalTransactions,
                int paidTransactions,
                long totalRevenueInr,
                int pendingTransactions,
                int activePremiumUsers,
                int pendingReports,
                double averageScorePct,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AuditLogEntry> recentActions) {
            this(adminProfile, totalStudents, activeStudents, totalExams, publishedExams, draftExams,
                    totalTests, liveTests, draftTests, totalAttempts, completedAttempts,
                    totalTransactions, paidTransactions, totalRevenueInr,
                    pendingTransactions, activePremiumUsers, pendingReports, averageScorePct,
                    exams, generatedTests, recentActions,
                    false, false, Collections.emptyList(), System.currentTimeMillis(), 0L);
        }

        public DashboardSnapshot(
                AdminProfile adminProfile,
                int totalStudents,
                int activeStudents,
                int totalExams,
                int publishedExams,
                int draftExams,
                int totalTests,
                int liveTests,
                int draftTests,
                int totalAttempts,
                int completedAttempts,
                int totalTransactions,
                int paidTransactions,
                long totalRevenueInr,
                int pendingTransactions,
                int activePremiumUsers,
                int pendingReports,
                double averageScorePct,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AuditLogEntry> recentActions,
                boolean isFromCache,
                boolean isStale,
                List<String> partialWarnings,
                long loadedAtMs,
                long loadDurationMs) {
            this(adminProfile, totalStudents, activeStudents, totalExams, publishedExams, draftExams, 0, 0,
                    totalTests, liveTests, draftTests, totalAttempts, completedAttempts,
                    totalTransactions, paidTransactions, totalRevenueInr,
                    pendingTransactions, activePremiumUsers, pendingReports, averageScorePct,
                    exams, generatedTests, recentActions,
                    isFromCache, isStale, partialWarnings, loadedAtMs, loadDurationMs);
        }

        public DashboardSnapshot(
                AdminProfile adminProfile,
                int totalStudents,
                int activeStudents,
                int totalExams,
                int publishedExams,
                int draftExams,
                int pausedExams,
                int archivedExams,
                int totalTests,
                int liveTests,
                int draftTests,
                int totalAttempts,
                int completedAttempts,
                int totalTransactions,
                int paidTransactions,
                long totalRevenueInr,
                int pendingTransactions,
                int activePremiumUsers,
                int pendingReports,
                double averageScorePct,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AuditLogEntry> recentActions,
                boolean isFromCache,
                boolean isStale,
                List<String> partialWarnings,
                long loadedAtMs,
                long loadDurationMs) {
            this(adminProfile, totalStudents, activeStudents, totalExams, publishedExams, draftExams,
                    pausedExams, archivedExams, totalTests, liveTests, draftTests, draftTests,
                    totalAttempts, completedAttempts, totalTransactions, paidTransactions, totalRevenueInr,
                    pendingTransactions, activePremiumUsers, pendingReports, averageScorePct,
                    false, false, 0L, 1,
                    exams, generatedTests, recentActions,
                    isFromCache, isStale, partialWarnings, loadedAtMs, loadDurationMs);
        }

        public DashboardSnapshot(
                AdminProfile adminProfile,
                int totalStudents,
                int activeStudents,
                int totalExams,
                int publishedExams,
                int draftExams,
                int pausedExams,
                int archivedExams,
                int totalTests,
                int liveTests,
                int pendingReviewTests,
                int draftTests,
                int totalAttempts,
                int completedAttempts,
                int totalTransactions,
                int paidTransactions,
                long totalRevenueInr,
                int pendingTransactions,
                int activePremiumUsers,
                int pendingReports,
                double averageScorePct,
                boolean hasAppStatus,
                boolean appMaintenanceMode,
                long appMaintenanceEndAt,
                int appMinSupportedVersionCode,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AuditLogEntry> recentActions,
                boolean isFromCache,
                boolean isStale,
                List<String> partialWarnings,
                long loadedAtMs,
                long loadDurationMs) {
            this(adminProfile, totalStudents, activeStudents, totalExams, publishedExams, draftExams,
                    pausedExams, archivedExams, totalTests, liveTests, pendingReviewTests, draftTests,
                    totalAttempts, completedAttempts, totalTransactions, paidTransactions, totalRevenueInr,
                    pendingTransactions, activePremiumUsers, pendingReports, averageScorePct,
                    hasAppStatus, appMaintenanceMode, 0L, appMaintenanceEndAt, appMinSupportedVersionCode,
                    exams, generatedTests, recentActions, isFromCache, isStale, partialWarnings, loadedAtMs, loadDurationMs);
        }

        public DashboardSnapshot(
                AdminProfile adminProfile,
                int totalStudents,
                int activeStudents,
                int totalExams,
                int publishedExams,
                int draftExams,
                int pausedExams,
                int archivedExams,
                int totalTests,
                int liveTests,
                int pendingReviewTests,
                int draftTests,
                int totalAttempts,
                int completedAttempts,
                int totalTransactions,
                int paidTransactions,
                long totalRevenueInr,
                int pendingTransactions,
                int activePremiumUsers,
                int pendingReports,
                double averageScorePct,
                boolean hasAppStatus,
                boolean appMaintenanceMode,
                long appMaintenanceStartedAt,
                long appMaintenanceEndAt,
                int appMinSupportedVersionCode,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AuditLogEntry> recentActions,
                boolean isFromCache,
                boolean isStale,
                List<String> partialWarnings,
                long loadedAtMs,
                long loadDurationMs) {
            this.adminProfile = adminProfile;
            this.totalStudents = totalStudents;
            this.activeStudents = activeStudents;
            this.totalExams = totalExams;
            this.publishedExams = publishedExams;
            this.draftExams = draftExams;
            this.pausedExams = Math.max(0, pausedExams);
            this.archivedExams = Math.max(0, archivedExams);
            this.totalTests = totalTests;
            this.liveTests = liveTests;
            this.pendingReviewTests = Math.max(0, pendingReviewTests);
            this.draftTests = draftTests;
            this.totalAttempts = totalAttempts;
            this.completedAttempts = completedAttempts;
            this.totalTransactions = totalTransactions;
            this.paidTransactions = paidTransactions;
            this.totalRevenueInr = totalRevenueInr;
            this.pendingTransactions = pendingTransactions;
            this.activePremiumUsers = activePremiumUsers;
            this.pendingReports = pendingReports;
            this.openReportsCount = Math.max(0, pendingReports);
            this.averageScorePct = averageScorePct;
            this.hasAppStatus = hasAppStatus;
            this.appMaintenanceMode = appMaintenanceMode;
            this.appMaintenanceStartedAt = Math.max(0L, appMaintenanceStartedAt);
            this.appMaintenanceEndAt = Math.max(0L, appMaintenanceEndAt);
            this.appMinSupportedVersionCode = Math.max(1, appMinSupportedVersionCode);
            this.exams = exams != null ? exams : Collections.emptyList();
            this.generatedTests = generatedTests != null ? generatedTests : Collections.emptyList();
            this.recentActions = recentActions != null ? recentActions : Collections.emptyList();
            this.isFromCache = isFromCache;
            this.isStale = isStale;
            this.partialWarnings = partialWarnings != null ? partialWarnings : Collections.emptyList();
            this.loadedAtMs = loadedAtMs;
            this.loadDurationMs = loadDurationMs;
        }

        public DashboardSnapshot asCacheCopy(boolean stale) {
            return new DashboardSnapshot(
                    adminProfile, totalStudents, activeStudents,
                    totalExams, publishedExams, draftExams, pausedExams, archivedExams,
                    totalTests, liveTests, pendingReviewTests, draftTests,
                    totalAttempts, completedAttempts,
                    totalTransactions, paidTransactions, totalRevenueInr,
                    pendingTransactions, activePremiumUsers, pendingReports, averageScorePct,
                    hasAppStatus, appMaintenanceMode, appMaintenanceStartedAt, appMaintenanceEndAt, appMinSupportedVersionCode,
                    exams, generatedTests, recentActions,
                    true, stale, partialWarnings, loadedAtMs, loadDurationMs);
        }

        public static DashboardSnapshot fromDashboardJson(JSONObject data, long fallbackDurationMs) {
            return EveAdminSystemModels.parseDashboardSnapshot(data, fallbackDurationMs);
        }

        public JSONObject toCacheJson() {
            return EveAdminSystemModels.dashboardSnapshotToCacheJson(this);
        }
    }

    public static final class BannerStats {
        public final int todayViews;
        public final int todayClicks;
        public final int last7Views;
        public final int last7Clicks;
        public final int totalViews;
        public final int totalClicks;
        public final double ctrPercent;

        public BannerStats(int todayViews, int todayClicks, int last7Views, int last7Clicks,
                           int totalViews, int totalClicks, double ctrPercent) {
            this.todayViews = Math.max(0, todayViews);
            this.todayClicks = Math.max(0, todayClicks);
            this.last7Views = Math.max(0, last7Views);
            this.last7Clicks = Math.max(0, last7Clicks);
            this.totalViews = Math.max(0, totalViews);
            this.totalClicks = Math.max(0, totalClicks);
            this.ctrPercent = Math.max(0.0, ctrPercent);
        }

        public static final BannerStats EMPTY = new BannerStats(0, 0, 0, 0, 0, 0, 0.0);
    }

    public static final class BannerKillSwitches {
        public final boolean bannersDisabled;
        public final boolean popupsDisabled;

        public BannerKillSwitches(boolean bannersDisabled, boolean popupsDisabled) {
            this.bannersDisabled = bannersDisabled;
            this.popupsDisabled = popupsDisabled;
        }
    }

    public static final class BannersManageResult {
        public final List<BannerItem> banners;
        public final BannerKillSwitches killSwitches;
        public final long serverNowMs;

        public BannersManageResult(List<BannerItem> banners, BannerKillSwitches killSwitches, long serverNowMs) {
            this.banners = banners != null ? banners : Collections.emptyList();
            this.killSwitches = killSwitches != null ? killSwitches : new BannerKillSwitches(false, false);
            this.serverNowMs = serverNowMs;
        }
    }

    public static final class BannerItem {
        public static final String PLACEMENT_HOME = "home";
        public static final String PLACEMENT_POPUP = "popup";
        public static final String PLACEMENT_EXAM = "exam";

        public static final String KIND_MEDIA = "media";
        public static final String KIND_STICKER_WISH = "sticker_wish";
        public static final String KIND_COUNTDOWN = "countdown";

        public static final String LINK_MODE_HIDDEN = "hidden";
        public static final String LINK_MODE_CUSTOM_NAME = "custom_name";

        public static final String ACTION_NONE = "none";
        public static final String ACTION_URL = "url";
        public static final String ACTION_EXAM = "exam";
        public static final String ACTION_PREMIUM = "premium";
        public static final String ACTION_ANNOUNCEMENTS = "announcements";

        public static final String STATUS_DRAFT = "draft";
        public static final String STATUS_ACTIVE = "active";
        public static final String STATUS_PAUSED = "paused";

        public static final String WISH_TRIGGER_FESTIVAL = "festival";
        public static final String WISH_TRIGGER_BIRTHDAY = "birthday";

        public static final String WISH_EFFECT_NONE = "none";
        public static final String WISH_EFFECT_FIREWORKS = "fireworks";
        public static final String WISH_EFFECT_SNOW = "snow";

        public static final String PRESET_SLIM_4_1 = "slim_4_1";
        public static final String PRESET_COMPACT_32_1 = "compact_32_1";
        public static final String PRESET_STANDARD_28_1 = "standard_28_1";
        public static final String PRESET_WIDE_22_1 = "wide_22_1";
        public static final String PRESET_MEDIUM_16_9 = "medium_16_9";
        public static final String PRESET_TALL_3_2 = "tall_3_2";
        public static final String PRESET_FEATURED_4_3 = "featured_4_3";
        public static final String PRESET_POPUP_COMPACT_16_9 = "popup_compact_16_9";
        public static final String PRESET_POPUP_STANDARD_4_3 = "popup_standard_4_3";
        public static final String PRESET_POPUP_SQUARE_1_1 = "popup_square_1_1";
        public static final String PRESET_POPUP_PORTRAIT_4_5 = "popup_portrait_4_5";
        public static final String PRESET_CUSTOM = "custom";

        public final String id;
        public final String imageUrl;
        public final String linkUrl;
        public final String linkLabel;
        public final int sortOrder;
        public final String mediaType;
        public final boolean active;
        public final String storagePath;

        public final String placement;
        public final String targetExamId;
        public final String contentKind;
        public final String sizePreset;
        public final int customHeightDp;
        public final String linkDisplayMode;
        public final String actionType;
        public final String actionTarget;
        public final String stickerDescriptor;
        public final String wishTitle;
        public final String wishSubtitle;
        public final String wishBgColors;
        public final boolean hideCloseButton;
        public final int autoDismissSeconds;
        public final long targetAt;
        public final String timezone;
        public final String countdownExpiredMode;
        public final String countdownExpiredText;
        public final int maxImpressionsPerDevice;
        public final String frequencyWindow;
        public final int capVersion;
        public final long startsAt;
        public final long endsAt;
        public final String status;
        public final String posterUrl;
        public final String fallbackMediaUrl;
        public final String contentDescription;
        public final long deletedAt;
        public final long updatedAt;
        public final String targetTier;
        public final BannerStats stats;

        public BannerItem(String id, String imageUrl, String linkUrl, String linkLabel, int sortOrder) {
            this(id, imageUrl, linkUrl, linkLabel, sortOrder, inferMediaType("", imageUrl), true, "");
        }

        public BannerItem(
                String id,
                String imageUrl,
                String linkUrl,
                String linkLabel,
                int sortOrder,
                String mediaType,
                boolean active,
                String storagePath) {
            this(
                    id, imageUrl, linkUrl, linkLabel, sortOrder, mediaType, active, storagePath,
                    PLACEMENT_HOME, "", KIND_MEDIA, PRESET_STANDARD_28_1, 0,
                    (linkLabel != null && !linkLabel.trim().isEmpty()) ? LINK_MODE_CUSTOM_NAME : LINK_MODE_HIDDEN,
                    (linkUrl != null && !linkUrl.trim().isEmpty()) ? ACTION_URL : ACTION_NONE,
                    linkUrl != null ? linkUrl.trim() : "",
                    "", "", "", "",
                    false, 0,
                    0L, "Asia/Kolkata", "hide", "",
                    0, "lifetime", 1,
                    0L, 0L, active ? STATUS_ACTIVE : STATUS_PAUSED,
                    "", "", "",
                    0L, 0L, "all", BannerStats.EMPTY);
        }

        public BannerItem(
                String id,
                String imageUrl,
                String linkUrl,
                String linkLabel,
                int sortOrder,
                String mediaType,
                boolean active,
                String storagePath,
                String placement,
                String targetExamId,
                String contentKind,
                String sizePreset,
                int customHeightDp,
                String linkDisplayMode,
                String actionType,
                String actionTarget,
                String stickerDescriptor,
                String wishTitle,
                String wishSubtitle,
                String wishBgColors,
                boolean hideCloseButton,
                int autoDismissSeconds,
                long targetAt,
                String timezone,
                String countdownExpiredMode,
                String countdownExpiredText,
                int maxImpressionsPerDevice,
                String frequencyWindow,
                int capVersion,
                long startsAt,
                long endsAt,
                String status,
                String posterUrl,
                String fallbackMediaUrl,
                String contentDescription,
                long deletedAt,
                long updatedAt,
                String targetTier,
                BannerStats stats) {
            this.id = id != null ? id : "";
            this.imageUrl = imageUrl != null ? imageUrl : "";
            this.linkUrl = linkUrl != null ? linkUrl : "";
            this.linkLabel = linkLabel != null ? linkLabel : "";
            this.sortOrder = sortOrder;
            this.contentKind = normalizeKind(contentKind);
            this.mediaType = KIND_MEDIA.equals(this.contentKind)
                    ? inferMediaType(mediaType, this.imageUrl + " " + (storagePath != null ? storagePath : ""))
                    : "";
            this.placement = normalizePlacement(placement);
            this.targetExamId = PLACEMENT_EXAM.equals(this.placement) && targetExamId != null ? targetExamId.trim() : "";
            String defaultPreset = PLACEMENT_POPUP.equals(this.placement) ? PRESET_POPUP_STANDARD_4_3 : PRESET_STANDARD_28_1;
            this.sizePreset = (sizePreset != null && !sizePreset.trim().isEmpty()) ? sizePreset.trim() : defaultPreset;
            this.customHeightDp = Math.max(0, customHeightDp);
            this.linkDisplayMode = LINK_MODE_CUSTOM_NAME.equalsIgnoreCase(linkDisplayMode) ? LINK_MODE_CUSTOM_NAME : LINK_MODE_HIDDEN;
            this.actionType = normalizeActionType(actionType, this.linkUrl);
            this.actionTarget = actionTarget != null ? actionTarget.trim() : (ACTION_URL.equals(this.actionType) ? this.linkUrl : "");
            this.stickerDescriptor = stickerDescriptor != null ? stickerDescriptor.trim() : "";
            this.wishTitle = wishTitle != null ? wishTitle.trim() : "";
            this.wishSubtitle = wishSubtitle != null ? wishSubtitle.trim() : "";
            this.wishBgColors = wishBgColors != null ? wishBgColors.trim() : "";
            this.hideCloseButton = KIND_STICKER_WISH.equals(this.contentKind) && hideCloseButton;
            this.autoDismissSeconds = Math.max(0, autoDismissSeconds);
            this.targetAt = Math.max(0L, targetAt);
            this.timezone = (timezone != null && !timezone.trim().isEmpty()) ? timezone.trim() : "Asia/Kolkata";
            this.countdownExpiredMode = (countdownExpiredMode != null && !countdownExpiredMode.trim().isEmpty()) ? countdownExpiredMode.trim() : "hide";
            this.countdownExpiredText = countdownExpiredText != null ? countdownExpiredText.trim() : "";
            this.maxImpressionsPerDevice = Math.max(0, maxImpressionsPerDevice);
            this.frequencyWindow = "daily".equalsIgnoreCase(frequencyWindow) ? "daily" : "lifetime";
            this.capVersion = Math.max(1, capVersion);
            this.startsAt = Math.max(0L, startsAt);
            this.endsAt = Math.max(0L, endsAt);
            this.status = normalizeStatus(status, active);
            this.active = STATUS_ACTIVE.equals(this.status) && active && deletedAt == 0L;
            this.storagePath = storagePath != null ? storagePath : "";
            this.posterUrl = posterUrl != null ? posterUrl.trim() : "";
            this.fallbackMediaUrl = fallbackMediaUrl != null ? fallbackMediaUrl.trim() : "";
            this.contentDescription = contentDescription != null ? contentDescription.trim() : "";
            this.deletedAt = Math.max(0L, deletedAt);
            this.updatedAt = Math.max(0L, updatedAt);
            this.targetTier = (targetTier != null && !targetTier.trim().isEmpty()) ? targetTier.trim() : "all";
            this.stats = stats != null ? stats : BannerStats.EMPTY;
        }

        private static String normalizePlacement(String raw) {
            if (PLACEMENT_POPUP.equalsIgnoreCase(raw)) return PLACEMENT_POPUP;
            if (PLACEMENT_EXAM.equalsIgnoreCase(raw)) return PLACEMENT_EXAM;
            return PLACEMENT_HOME;
        }

        private static String normalizeKind(String raw) {
            if (KIND_STICKER_WISH.equalsIgnoreCase(raw)) return KIND_STICKER_WISH;
            if (KIND_COUNTDOWN.equalsIgnoreCase(raw)) return KIND_COUNTDOWN;
            return KIND_MEDIA;
        }

        private static String normalizeActionType(String raw, String fallbackUrl) {
            if (ACTION_URL.equalsIgnoreCase(raw)) return ACTION_URL;
            if (ACTION_EXAM.equalsIgnoreCase(raw)) return ACTION_EXAM;
            if (ACTION_PREMIUM.equalsIgnoreCase(raw)) return ACTION_PREMIUM;
            if (ACTION_ANNOUNCEMENTS.equalsIgnoreCase(raw)) return ACTION_ANNOUNCEMENTS;
            if (ACTION_NONE.equalsIgnoreCase(raw)) return ACTION_NONE;
            return (fallbackUrl != null && !fallbackUrl.trim().isEmpty()) ? ACTION_URL : ACTION_NONE;
        }

        private static String normalizeStatus(String raw, boolean activeFallback) {
            if (STATUS_DRAFT.equalsIgnoreCase(raw)) return STATUS_DRAFT;
            if (STATUS_PAUSED.equalsIgnoreCase(raw)) return STATUS_PAUSED;
            if (STATUS_ACTIVE.equalsIgnoreCase(raw)) return STATUS_ACTIVE;
            return activeFallback ? STATUS_ACTIVE : STATUS_PAUSED;
        }

        public boolean isVideo() {
            return KIND_MEDIA.equals(contentKind) && "video".equalsIgnoreCase(mediaType);
        }

        public boolean isGif() {
            return KIND_MEDIA.equals(contentKind) && "gif".equalsIgnoreCase(mediaType);
        }

        public boolean isStickerWish() {
            return KIND_STICKER_WISH.equals(contentKind);
        }

        public boolean isCountdown() {
            return KIND_COUNTDOWN.equals(contentKind);
        }

        public static String encodeWishMeta(@Nullable String trigger, @Nullable String effect) {
            String safeTrigger = WISH_TRIGGER_BIRTHDAY.equalsIgnoreCase(trigger)
                    ? WISH_TRIGGER_BIRTHDAY
                    : WISH_TRIGGER_FESTIVAL;
            String safeEffect;
            if (WISH_EFFECT_FIREWORKS.equalsIgnoreCase(effect)) {
                safeEffect = WISH_EFFECT_FIREWORKS;
            } else if (WISH_EFFECT_SNOW.equalsIgnoreCase(effect)) {
                safeEffect = WISH_EFFECT_SNOW;
            } else {
                safeEffect = WISH_EFFECT_NONE;
            }
            return "transparent|trigger=" + safeTrigger + "|effect=" + safeEffect;
        }

        public static String parseWishTrigger(@Nullable String rawWishBgColors) {
            if (rawWishBgColors == null || rawWishBgColors.trim().isEmpty()) {
                return WISH_TRIGGER_FESTIVAL;
            }
            String[] tokens = rawWishBgColors.split("\\|");
            for (String token : tokens) {
                if (token == null) continue;
                String t = token.trim().toLowerCase(Locale.US);
                if (t.startsWith("trigger=")) {
                    String val = t.substring("trigger=".length()).trim();
                    return WISH_TRIGGER_BIRTHDAY.equals(val) ? WISH_TRIGGER_BIRTHDAY : WISH_TRIGGER_FESTIVAL;
                }
            }
            return WISH_TRIGGER_FESTIVAL;
        }

        public static String parseWishEffect(@Nullable String rawWishBgColors) {
            if (rawWishBgColors == null || rawWishBgColors.trim().isEmpty()) {
                return WISH_EFFECT_NONE;
            }
            String[] tokens = rawWishBgColors.split("\\|");
            for (String token : tokens) {
                if (token == null) continue;
                String t = token.trim().toLowerCase(Locale.US);
                if (t.startsWith("effect=")) {
                    String val = t.substring("effect=".length()).trim();
                    if (WISH_EFFECT_FIREWORKS.equals(val)) return WISH_EFFECT_FIREWORKS;
                    if (WISH_EFFECT_SNOW.equals(val)) return WISH_EFFECT_SNOW;
                    return WISH_EFFECT_NONE;
                }
            }
            return WISH_EFFECT_NONE;
        }

        public static String formatWishEffectLabel(@Nullable String effect) {
            if (WISH_EFFECT_FIREWORKS.equalsIgnoreCase(effect)) return "Fireworks";
            if (WISH_EFFECT_SNOW.equalsIgnoreCase(effect)) return "Snowfall";
            return "None";
        }

        public String getWishTrigger() {
            return parseWishTrigger(wishBgColors);
        }

        public String getWishEffect() {
            return parseWishEffect(wishBgColors);
        }

        public boolean isBirthdayWish() {
            return isStickerWish() && WISH_TRIGGER_BIRTHDAY.equals(getWishTrigger());
        }

        public boolean isDraft() {
            return STATUS_DRAFT.equals(status);
        }

        public boolean isScheduledForFuture(long nowMs) {
            return startsAt > 0L && nowMs < startsAt;
        }

        public boolean isExpired(long nowMs) {
            return endsAt > 0L && nowMs >= endsAt;
        }

        public boolean isEligibleNow(long nowMs) {
            if (!active || deletedAt > 0L || !STATUS_ACTIVE.equals(status)) return false;
            if (isBirthdayWish()) return true;
            if (isScheduledForFuture(nowMs) || isExpired(nowMs)) return false;
            if (isCountdown() && targetAt > 0L && nowMs >= targetAt && "hide".equalsIgnoreCase(countdownExpiredMode)) {
                return false;
            }
            return true;
        }

        public boolean hasAction() {
            if (ACTION_NONE.equals(actionType)) return false;
            if (ACTION_URL.equals(actionType) || ACTION_EXAM.equals(actionType)) {
                return !actionTarget.isEmpty();
            }
            return true;
        }

        public String getEffectiveTitle() {
            if (!wishTitle.isEmpty()) return wishTitle;
            if (!linkLabel.isEmpty()) return linkLabel;
            if (!contentDescription.isEmpty()) return contentDescription;
            return "";
        }

        public String getMediaTypeBadge() {
            if (isStickerWish()) return "Wish";
            if (isCountdown()) return "Countdown";
            if (isVideo()) return "Video";
            if (isGif()) return "GIF";
            return "Image";
        }

        public String getPlacementBadge() {
            if (PLACEMENT_POPUP.equals(placement)) return "Popup";
            if (PLACEMENT_EXAM.equals(placement)) return "Exam";
            return "Home";
        }

        public String getEffectiveStatusLabel(long nowMs) {
            if (deletedAt > 0L) return "Deleted";
            if (STATUS_DRAFT.equals(status)) return "Draft";
            if (STATUS_PAUSED.equals(status) || !active) return "Paused";
            if (isExpired(nowMs)) return "Expired";
            if (isScheduledForFuture(nowMs)) return "Scheduled";
            return "Active";
        }

        public static float getPresetAspectRatio(String preset) {
            if (preset == null) return 2.8f;
            switch (preset.trim().toLowerCase(Locale.US)) {
                case PRESET_SLIM_4_1: return 4.0f;
                case PRESET_COMPACT_32_1: return 3.2f;
                case PRESET_STANDARD_28_1: return 2.8f;
                case PRESET_WIDE_22_1: return 2.2f;
                case PRESET_MEDIUM_16_9:
                case PRESET_POPUP_COMPACT_16_9:
                    return 16f / 9f;
                case PRESET_TALL_3_2: return 1.5f;
                case PRESET_FEATURED_4_3:
                case PRESET_POPUP_STANDARD_4_3:
                    return 4f / 3f;
                case PRESET_POPUP_SQUARE_1_1: return 1.0f;
                case PRESET_POPUP_PORTRAIT_4_5: return 0.8f;
                default: return 2.8f;
            }
        }

        public static String getPresetLabel(String preset) {
            if (preset == null) return "Standard (2.8:1)";
            switch (preset.trim().toLowerCase(Locale.US)) {
                case PRESET_SLIM_4_1: return "Slim (4:1)";
                case PRESET_COMPACT_32_1: return "Compact (3.2:1)";
                case PRESET_STANDARD_28_1: return "Standard (2.8:1)";
                case PRESET_WIDE_22_1: return "Wide (2.2:1)";
                case PRESET_MEDIUM_16_9: return "Medium (16:9)";
                case PRESET_TALL_3_2: return "Tall (3:2)";
                case PRESET_FEATURED_4_3: return "Featured (4:3)";
                case PRESET_POPUP_COMPACT_16_9: return "Compact (16:9)";
                case PRESET_POPUP_STANDARD_4_3: return "Standard (4:3)";
                case PRESET_POPUP_SQUARE_1_1: return "Square (1:1)";
                case PRESET_POPUP_PORTRAIT_4_5: return "Portrait Card (4:5)";
                case PRESET_CUSTOM: return "Custom Height";
                default: return "Standard (2.8:1)";
            }
        }

        public static String[] getPresetsForPlacement(String placement) {
            if (PLACEMENT_POPUP.equalsIgnoreCase(placement)) {
                return new String[] {
                        PRESET_POPUP_COMPACT_16_9,
                        PRESET_POPUP_STANDARD_4_3,
                        PRESET_POPUP_SQUARE_1_1,
                        PRESET_POPUP_PORTRAIT_4_5
                };
            }
            return new String[] {
                    PRESET_SLIM_4_1,
                    PRESET_COMPACT_32_1,
                    PRESET_STANDARD_28_1,
                    PRESET_WIDE_22_1,
                    PRESET_MEDIUM_16_9,
                    PRESET_TALL_3_2,
                    PRESET_FEATURED_4_3
            };
        }

        public int computeHeightPx(int cardWidthPx, float density) {
            if ((isGif() || isStickerWish()) && customHeightDp > 0) {
                int clampedDp = isGif()
                        ? Math.min(260, Math.max(72, customHeightDp))
                        : Math.min(200, Math.max(64, customHeightDp));
                return Math.round(clampedDp * density);
            }
            if (isStickerWish()) {
                return Math.round(132 * density);
            }
            if (isCountdown() && PRESET_CUSTOM.equals(sizePreset) && customHeightDp > 0) {
                return Math.round(Math.min(260, Math.max(88, customHeightDp)) * density);
            }
            if (cardWidthPx > 0) {
                float ratio = getPresetAspectRatio(sizePreset);
                int h = Math.round(cardWidthPx / Math.max(0.5f, ratio));
                int minPx = Math.round(72 * density);
                int maxPx = Math.round((PLACEMENT_POPUP.equals(placement) ? 460 : 320) * density);
                return Math.min(maxPx, Math.max(minPx, h));
            }
            return Math.round(128 * density);
        }

        private static String inferMediaType(String declared, String urlHint) {
            if ("video".equalsIgnoreCase(declared)) return "video";
            if ("gif".equalsIgnoreCase(declared)) return "gif";
            String lower = urlHint != null ? urlHint.toLowerCase(Locale.US) : "";
            if (lower.contains(".mp4") || lower.contains(".webm")) return "video";
            if (lower.contains(".gif")) return "gif";
            if ("image".equalsIgnoreCase(declared)) return "image";
            return "image";
        }

        public static List<BannerItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parseBannerList(arr);
        }
    }

    public static final class PollItem {
        public final String id;
        public final String question;
        public final List<String> options;
        public final boolean active;
        public final int totalVotes;
        public final java.util.Map<Integer, Integer> voteCounts;
        public final long createdAt;
        public final long endsAt;
        public final String createdBy;
        public final boolean isQuiz;
        public final int correctOptionIndex;
        public final String explanation;
        public final int accuracyPercent;
        public final String targetCategory;
        public final String targetExamId;
        public final boolean isSilent;
        public final long roomMsgId;

        public PollItem(String id, String question, List<String> options, boolean active, int totalVotes) {
            this(id, question, options, active, totalVotes, null, 0L, 0L, "", true, -1, "", -1, "All Users", "", false, 0L);
        }

        public PollItem(
                String id,
                String question,
                List<String> options,
                boolean active,
                int totalVotes,
                java.util.Map<Integer, Integer> voteCounts,
                long createdAt,
                long endsAt,
                String createdBy) {
            this(id, question, options, active, totalVotes, voteCounts, createdAt, endsAt, createdBy, true, -1, "", -1, "All Users", "", false, 0L);
        }

        public PollItem(
                String id,
                String question,
                List<String> options,
                boolean active,
                int totalVotes,
                java.util.Map<Integer, Integer> voteCounts,
                long createdAt,
                long endsAt,
                String createdBy,
                boolean isQuiz,
                int correctOptionIndex,
                String explanation) {
            this(id, question, options, active, totalVotes, voteCounts, createdAt, endsAt, createdBy,
                    isQuiz, correctOptionIndex, explanation, -1, "All Users", "", false, 0L);
        }

        public PollItem(
                String id,
                String question,
                List<String> options,
                boolean active,
                int totalVotes,
                java.util.Map<Integer, Integer> voteCounts,
                long createdAt,
                long endsAt,
                String createdBy,
                boolean isQuiz,
                int correctOptionIndex,
                String explanation,
                int accuracyPercent,
                String targetCategory,
                String targetExamId,
                boolean isSilent,
                long roomMsgId) {
            this.id = id != null ? id : "";
            this.question = question != null ? question : "";
            this.options = options != null ? Collections.unmodifiableList(new ArrayList<>(options)) : Collections.emptyList();
            this.active = active;
            this.totalVotes = Math.max(0, totalVotes);
            this.voteCounts = voteCounts != null
                    ? Collections.unmodifiableMap(new java.util.HashMap<>(voteCounts))
                    : Collections.emptyMap();
            this.createdAt = createdAt;
            this.endsAt = endsAt;
            this.createdBy = createdBy != null ? createdBy : "";
            this.isQuiz = isQuiz;
            this.correctOptionIndex = correctOptionIndex;
            this.explanation = explanation != null ? explanation : "";
            this.accuracyPercent = accuracyPercent;
            this.targetCategory = targetCategory != null && !targetCategory.trim().isEmpty() ? targetCategory.trim() : "All Users";
            this.targetExamId = targetExamId != null ? targetExamId.trim() : "";
            this.isSilent = isSilent;
            this.roomMsgId = Math.max(0L, roomMsgId);
        }

        public int getVotesForOption(int index) {
            Integer v = voteCounts.get(index);
            return v != null ? Math.max(0, v) : 0;
        }

        public static List<PollItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parsePollList(arr);
        }
    }

    public static final class BroadcastItem {
        public final String id;
        public final String title;
        public final String message;
        public final long sentAt;
        public final String sentBy;
        public final String stickerDocId;
        public final String stickerAccessHash;
        public final int stickerDcId;
        public final String stickerEmoji;
        public final String status;
        public final long scheduledAt;
        public final long updatedAt;
        public final String targetCategory;
        public final String targetExamId;
        public final boolean isSilent;
        public final boolean isPinned;
        public final long pinnedUntil;
        public final long roomMsgId;

        public BroadcastItem(String id, String title, String message, long sentAt, String sentBy) {
            this(id, title, message, sentAt, sentBy, "", "", 0, "", "sent", 0L, 0L, "All Users", "", false, false, 0L, 0L);
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                long sentAt,
                String sentBy,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji) {
            this(id, title, message, sentAt, sentBy, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, "sent", 0L, 0L, "All Users", "", false, false, 0L, 0L);
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                long sentAt,
                String sentBy,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji,
                String status,
                long scheduledAt,
                long updatedAt) {
            this(id, title, message, sentAt, sentBy, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, status, scheduledAt, updatedAt,
                    "All Users", "", false, false, 0L, 0L);
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                long sentAt,
                String sentBy,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji,
                String status,
                long scheduledAt,
                long updatedAt,
                String targetCategory,
                String targetExamId,
                boolean isSilent,
                boolean isPinned,
                long pinnedUntil,
                long roomMsgId) {
            this.id = id != null ? id : "";
            this.title = title != null ? title : "";
            this.message = message != null ? message : "";
            this.sentAt = sentAt;
            this.sentBy = sentBy != null ? sentBy : "";
            this.stickerDocId = stickerDocId != null ? stickerDocId : "";
            this.stickerAccessHash = stickerAccessHash != null ? stickerAccessHash : "";
            this.stickerDcId = Math.max(0, stickerDcId);
            this.stickerEmoji = stickerEmoji != null ? stickerEmoji : "";
            String st = status != null ? status.trim().toLowerCase(Locale.US) : "sent";
            this.status = st.isEmpty() ? "sent" : st;
            this.scheduledAt = Math.max(0L, scheduledAt);
            this.updatedAt = Math.max(0L, updatedAt);
            this.targetCategory = targetCategory != null && !targetCategory.trim().isEmpty() ? targetCategory.trim() : "All Users";
            this.targetExamId = targetExamId != null ? targetExamId.trim() : "";
            this.isSilent = isSilent;
            this.isPinned = isPinned;
            this.pinnedUntil = Math.max(0L, pinnedUntil);
            this.roomMsgId = Math.max(0L, roomMsgId);
        }

        public boolean isScheduled() {
            return "scheduled".equalsIgnoreCase(status);
        }

        public boolean isCancelled() {
            return "cancelled".equalsIgnoreCase(status);
        }

        public static List<BroadcastItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parseBroadcastList(arr);
        }
    }

    public static final class ReportGroupPage {
        public final List<QuestionReportItem> items;
        @Nullable public final String nextCursor;
        public final boolean hasMore;

        public ReportGroupPage(List<QuestionReportItem> items, @Nullable String nextCursor, boolean hasMore) {
            this.items = items != null ? items : Collections.emptyList();
            this.nextCursor = nextCursor != null && !nextCursor.trim().isEmpty() ? nextCursor.trim() : null;
            this.hasMore = hasMore;
        }
    }

    public static final class QuestionReportItem {
        public final String id;
        public final String questionId;
        public final String examName;
        public final String questionText;
        public final String reason;
        public final String comment;
        public final String studentEmail;
        public final String status;
        public final long timestamp;
        public final String groupKey;
        public final String reportType;
        public final int reportCycleId;
        public final boolean isReopened;
        public final int distinctReporters;
        public final int totalReports;
        public final String reasonCountsSummary;
        public final long oldestPendingAt;
        public final String dismissReason;
        public final String resolutionNote;
        public final long resolvedAt;

        public QuestionReportItem(String id, String examName, String questionText, String reason, String comment, String studentEmail, String status, long timestamp) {
            this(id, "", examName, questionText, reason, comment, studentEmail, status, timestamp);
        }

        public QuestionReportItem(String id, String questionId, String examName, String questionText, String reason, String comment, String studentEmail, String status, long timestamp) {
            this(id, questionId, examName, questionText, reason, comment, studentEmail, status, timestamp,
                    "", "content", 1, false, 1, 1, "", timestamp, "", "", 0L);
        }

        public QuestionReportItem(
                String id, String questionId, String examName, String questionText,
                String reason, String comment, String studentEmail, String status, long timestamp,
                String groupKey, String reportType, int reportCycleId, boolean isReopened,
                int distinctReporters, int totalReports, String reasonCountsSummary,
                long oldestPendingAt, String dismissReason, String resolutionNote, long resolvedAt) {
            this.id = id != null ? id : "";
            this.questionId = questionId != null ? questionId : "";
            this.examName = examName != null ? examName : "";
            this.questionText = questionText != null ? questionText : "";
            this.reason = reason != null ? reason : "";
            this.comment = comment != null ? comment : "";
            this.studentEmail = studentEmail != null ? studentEmail : "";
            this.status = status != null ? status : "pending";
            this.timestamp = timestamp;
            this.groupKey = groupKey != null ? groupKey : "";
            this.reportType = reportType != null && !reportType.trim().isEmpty() ? reportType.trim().toLowerCase(Locale.US) : "content";
            this.reportCycleId = Math.max(1, reportCycleId);
            this.isReopened = isReopened || this.reportCycleId > 1;
            this.distinctReporters = Math.max(1, distinctReporters);
            this.totalReports = Math.max(1, totalReports);
            this.reasonCountsSummary = reasonCountsSummary != null ? reasonCountsSummary : "";
            this.oldestPendingAt = oldestPendingAt > 0L ? oldestPendingAt : timestamp;
            this.dismissReason = dismissReason != null ? dismissReason : "";
            this.resolutionNote = resolutionNote != null ? resolutionNote : "";
            this.resolvedAt = Math.max(0L, resolvedAt);
        }

        public static List<QuestionReportItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parseQuestionReportList(arr);
        }
    }

    public static final class FeedbackMessageItem {
        public final String id;
        public final String userEmail;
        public final String message;
        public final String adminReply;
        public final boolean read;
        public final long createdAt;

        public FeedbackMessageItem(String id, String userEmail, String message, String adminReply, boolean read, long createdAt) {
            this.id = id != null ? id : "";
            this.userEmail = userEmail != null ? userEmail : "";
            this.message = message != null ? message : "";
            this.adminReply = adminReply != null ? adminReply : "";
            this.read = read;
            this.createdAt = createdAt;
        }

        public static List<FeedbackMessageItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parseFeedbackMessageList(arr);
        }
    }

    public static final class FeedbackPostItem {
        public final String id;
        public final String title;
        public final String message;
        public final long createdAt;

        public FeedbackPostItem(String id, String title, String message, long createdAt) {
            this.id = id != null ? id : "";
            this.title = title != null ? title : "";
            this.message = message != null ? message : "";
            this.createdAt = createdAt;
        }

        public static List<FeedbackPostItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parseFeedbackPostList(arr);
        }
    }

    public static final class ExamAnalyticsItem {
        public final String examId;
        public final String examName;
        public final String category;
        public final String parentExamId;
        public final String parentExamName;
        public final int attemptCount;
        public final int uniqueUsers;
        public final double averageScore;
        public final double highestScore;
        public final double avgNormalizedPct;
        public final String declaredDifficulty;

        public ExamAnalyticsItem(String examId, String examName, int attemptCount, double averageScore, double highestScore) {
            this(examId, examName, "General", attemptCount, averageScore, highestScore);
        }

        public ExamAnalyticsItem(String examId, String examName, String category, int attemptCount, double averageScore, double highestScore) {
            this(examId, examName, category, "", "", attemptCount, 0, averageScore, highestScore, 0.0, "");
        }

        public ExamAnalyticsItem(
                String examId,
                String examName,
                String category,
                String parentExamId,
                String parentExamName,
                int attemptCount,
                int uniqueUsers,
                double averageScore,
                double highestScore,
                double avgNormalizedPct,
                String declaredDifficulty) {
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.parentExamId = parentExamId != null ? parentExamId.trim() : "";
            this.parentExamName = parentExamName != null ? parentExamName.trim() : "";
            this.attemptCount = attemptCount;
            this.uniqueUsers = Math.max(0, uniqueUsers);
            this.averageScore = averageScore;
            this.highestScore = highestScore;
            this.avgNormalizedPct = avgNormalizedPct;
            this.declaredDifficulty = declaredDifficulty != null ? declaredDifficulty.trim().toLowerCase(Locale.US) : "";
        }

        public String getScopedDisplayName() {
            if (!parentExamName.isEmpty() && !examName.isEmpty() && !parentExamName.equalsIgnoreCase(examName)) {
                return parentExamName + " \u2022 " + examName;
            }
            return examName;
        }

        public static List<ExamAnalyticsItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseExamAnalyticsList(arr);
        }
    }

    public static final class ScopedExamAnalyticsBundle {
        public final List<ExamAnalyticsItem> items;
        public final String parentExamName;
        public final int windowDays;
        public final int sampleCount;
        public final int attemptCount;
        public final int uniqueUsers;
        public final double avgNormalizedPct;
        public final String declaredDifficulty;
        public final String declaredDifficultyLabel;
        public final String difficultyBreakdownText;

        public ScopedExamAnalyticsBundle(
                List<ExamAnalyticsItem> items,
                String parentExamName,
                int windowDays,
                int sampleCount,
                int attemptCount,
                int uniqueUsers,
                double avgNormalizedPct,
                String declaredDifficulty,
                String declaredDifficultyLabel,
                String difficultyBreakdownText) {
            this.items = items != null ? items : Collections.emptyList();
            this.parentExamName = parentExamName != null ? parentExamName : "";
            this.windowDays = Math.max(0, windowDays);
            this.sampleCount = Math.max(0, sampleCount);
            this.attemptCount = Math.max(0, attemptCount);
            this.uniqueUsers = Math.max(0, uniqueUsers);
            this.avgNormalizedPct = avgNormalizedPct;
            this.declaredDifficulty = declaredDifficulty != null ? declaredDifficulty : "";
            this.declaredDifficultyLabel = declaredDifficultyLabel != null ? declaredDifficultyLabel : "";
            this.difficultyBreakdownText = difficultyBreakdownText != null ? difficultyBreakdownText : "";
        }
    }

    public static final class QuestionAnalyticsItem {
        public final String id;
        public final String examId;
        public final String examName;
        public final String questionId;
        public final int questionNumber;
        public final String questionText;
        public final String topic;
        public final int attempts;
        public final int correct;
        public final int wrong;
        public final int unattempted;
        public final double wrongRate;
        public final double accuracy;

        public QuestionAnalyticsItem(
                String id,
                String examId,
                String examName,
                String questionId,
                int questionNumber,
                String questionText,
                String topic,
                int attempts,
                int correct,
                int wrong,
                int unattempted,
                double wrongRate,
                double accuracy) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.questionId = questionId != null ? questionId : "";
            this.questionNumber = Math.max(0, questionNumber);
            this.questionText = questionText != null ? questionText : "";
            this.topic = topic != null ? topic : "";
            this.attempts = Math.max(0, attempts);
            this.correct = Math.max(0, correct);
            this.wrong = Math.max(0, wrong);
            this.unattempted = Math.max(0, unattempted);
            this.wrongRate = wrongRate;
            this.accuracy = accuracy;
        }

        public static List<QuestionAnalyticsItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseQuestionAnalyticsList(arr);
        }
    }

    public static final class CrashSignatureItem {
        public final String signature;
        public final String exceptionClass;
        public final String topFrame;
        public final String sanitizedMessage;
        public final int occurrenceCount;
        public final String status;
        public final String suggestedCause;
        public final long firstSeen;
        public final long lastSeen;
        public final String plainEnglishSummary;
        public final String whereItHappened;

        public CrashSignatureItem(String signature, String exceptionClass, String topFrame, String sanitizedMessage, int occurrenceCount, String status, String suggestedCause, long lastSeen) {
            this(signature, exceptionClass, topFrame, sanitizedMessage, occurrenceCount, status, suggestedCause, 0L, lastSeen, "", "");
        }

        public CrashSignatureItem(
                String signature,
                String exceptionClass,
                String topFrame,
                String sanitizedMessage,
                int occurrenceCount,
                String status,
                String suggestedCause,
                long firstSeen,
                long lastSeen,
                String plainEnglishSummary,
                String whereItHappened) {
            this.signature = signature != null ? signature : "";
            this.exceptionClass = exceptionClass != null ? exceptionClass : "";
            this.topFrame = topFrame != null ? topFrame : "";
            this.sanitizedMessage = sanitizedMessage != null ? sanitizedMessage : "";
            this.occurrenceCount = occurrenceCount;
            this.status = status != null ? status : "open";
            this.suggestedCause = suggestedCause != null ? suggestedCause : "";
            this.firstSeen = firstSeen;
            this.lastSeen = lastSeen;
            this.plainEnglishSummary = plainEnglishSummary != null ? plainEnglishSummary : "";
            this.whereItHappened = whereItHappened != null ? whereItHappened : "";
        }

        public boolean isResolved() {
            return "resolved".equalsIgnoreCase(status);
        }

        public static CrashSignatureItem fromJson(JSONObject o) {
            return EveAdminSystemModels.parseCrashSignature(o);
        }

        public static List<CrashSignatureItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseCrashSignatureList(arr);
        }
    }

    public static final class CrashIncidentItem {
        public final String id;
        public final String appVersionName;
        public final int appVersionCode;
        public final int androidSdk;
        public final String deviceModel;
        public final String anrOrExitReason;
        public final String sanitizedFramesJson;
        public final long timestamp;
        public final boolean isSynthetic;

        public CrashIncidentItem(
                String id,
                String appVersionName,
                int appVersionCode,
                int androidSdk,
                String deviceModel,
                String anrOrExitReason,
                String sanitizedFramesJson,
                long timestamp,
                boolean isSynthetic) {
            this.id = id != null ? id : "";
            this.appVersionName = appVersionName != null ? appVersionName : "";
            this.appVersionCode = appVersionCode;
            this.androidSdk = androidSdk;
            this.deviceModel = deviceModel != null ? deviceModel : "";
            this.anrOrExitReason = anrOrExitReason != null ? anrOrExitReason : "";
            this.sanitizedFramesJson = sanitizedFramesJson != null ? sanitizedFramesJson : "";
            this.timestamp = timestamp;
            this.isSynthetic = isSynthetic;
        }

        public static List<CrashIncidentItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseCrashIncidentList(arr);
        }
    }

    public static final class CrashDetailBundle {
        public final CrashSignatureItem signature;
        public final List<CrashIncidentItem> incidents;
        public final String latestFramesText;

        public CrashDetailBundle(CrashSignatureItem signature, List<CrashIncidentItem> incidents) {
            this.signature = signature;
            this.incidents = incidents != null ? Collections.unmodifiableList(incidents) : Collections.emptyList();
            // Prepared on the repository executor before posting the detail to the UI.
            this.latestFramesText = this.incidents.isEmpty() ? ""
                    : formatFramesJson(this.incidents.get(0).sanitizedFramesJson);
        }

        private static String formatFramesJson(String json) {
            if (json == null || json.trim().isEmpty()) return "";
            try {
                JSONArray arr = new JSONArray(json);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append("at ").append(arr.optString(i, ""));
                }
                return sb.toString();
            } catch (JSONException ignored) {
                // Raw text stacktrace fallback is expected when stored frames are not a JSON array.
                return json;
            }
        }
    }

    public static final class SecurityEventItem {
        public final String id;
        public final String kind;
        public final String severity;
        public final String operation;
        public final String category;
        public final int status;
        public final boolean retryable;
        public final String correlationId;
        public final String plainEnglishTitle;
        public final String plainEnglishDetail;
        public final long timestamp;

        public SecurityEventItem(
                String id,
                String kind,
                String severity,
                String operation,
                String category,
                int status,
                boolean retryable,
                String correlationId,
                String plainEnglishTitle,
                String plainEnglishDetail,
                long timestamp) {
            this.id = id != null ? id : "";
            this.kind = kind != null ? kind : "app_error";
            this.severity = severity != null ? severity : "low";
            this.operation = operation != null ? operation : "";
            this.category = category != null ? category : "";
            this.status = status;
            this.retryable = retryable;
            this.correlationId = correlationId != null ? correlationId : "";
            this.plainEnglishTitle = plainEnglishTitle != null ? plainEnglishTitle : "";
            this.plainEnglishDetail = plainEnglishDetail != null ? plainEnglishDetail : "";
            this.timestamp = timestamp;
        }

        public boolean isSecurityAlert() {
            return "security".equalsIgnoreCase(kind);
        }

        public static List<SecurityEventItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseSecurityEventList(arr);
        }
    }

    public static final class SecurityEventsBundle {
        public final List<SecurityEventItem> events;
        public final int securityCount;
        public final int errorCount;

        public SecurityEventsBundle(List<SecurityEventItem> events, int securityCount, int errorCount) {
            this.events = events != null ? Collections.unmodifiableList(events) : Collections.emptyList();
            this.securityCount = Math.max(0, securityCount);
            this.errorCount = Math.max(0, errorCount);
        }
    }

    public static final class AppConfigModel {
        public final int minSupportedVersionCode;
        public final int latestVersionCode;
        public final String updateUrl;
        public final String updateMessage;
        public final boolean maintenanceMode;
        public final String maintenanceMessage;
        public final String maintenanceEta;
        public final long maintenanceStartedAt;
        public final long maintenanceStartAt;
        public final long maintenanceEndAt;
        public final String maintenanceBannerType;
        public final String maintenanceTimerStyle;
        public final boolean maintenanceAdminBypass;
        public final String maintenanceAvatarUrl;
        public final String maintenanceAvatarEmoji;
        public final List<String> maintenanceAvatarPool;
        public final String defaultPublishMode;
        public final String announcementChannelName;
        public final String announcementChannelAvatarUrl;
        public final String announcementChannelAvatarEmoji;
        public final String officialTelegramChannelUsername;
        public final String officialTelegramSupportUsername;
        public final String aiProvider;
        public final String aiModel;
        public final String aiThinkingLevel;
        public final int aiTimeoutMs;
        public final Map<String, Boolean> configuredSecrets;
        public final long updatedAt;
        public final String updatedBy;
        public final org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme;
        public final boolean showLeaderboardRankDelta;

        public AppConfigModel(int minSupportedVersionCode, boolean maintenanceMode, String maintenanceMessage, String defaultPublishMode) {
            this(minSupportedVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode, "Announcements", "", "", "", "gemini", "", "");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                boolean maintenanceMode,
                String maintenanceMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl) {
            this(minSupportedVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode,
                    announcementChannelName, announcementChannelAvatarUrl, "", "", "gemini", "", "");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                boolean maintenanceMode,
                String maintenanceMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername) {
            this(minSupportedVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode,
                    announcementChannelName, announcementChannelAvatarUrl,
                    officialTelegramChannelUsername, officialTelegramSupportUsername, "gemini", "", "");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                boolean maintenanceMode,
                String maintenanceMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel) {
            this(minSupportedVersionCode, maintenanceMode, maintenanceMessage, defaultPublishMode,
                    announcementChannelName, announcementChannelAvatarUrl,
                    officialTelegramChannelUsername, officialTelegramSupportUsername, aiProvider, aiModel, "");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                boolean maintenanceMode,
                String maintenanceMessage,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String announcementChannelAvatarEmoji) {
            this(minSupportedVersionCode, minSupportedVersionCode, "", "",
                    maintenanceMode, maintenanceMessage, "", 0L, 0L, "info", true,
                    defaultPublishMode, announcementChannelName, announcementChannelAvatarUrl, announcementChannelAvatarEmoji,
                    officialTelegramChannelUsername, officialTelegramSupportUsername,
                    aiProvider, aiModel, "medium", 45000, null, 0L, "");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy) {
            this(minSupportedVersionCode, latestVersionCode, updateUrl, updateMessage, maintenanceMode,
                    maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, defaultPublishMode, announcementChannelName,
                    announcementChannelAvatarUrl, announcementChannelAvatarEmoji, officialTelegramChannelUsername,
                    officialTelegramSupportUsername, aiProvider, aiModel, aiThinkingLevel,
                    aiTimeoutMs, configuredSecrets, updatedAt, updatedBy,
                    org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY);
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme) {
            this(minSupportedVersionCode, latestVersionCode, updateUrl, updateMessage, maintenanceMode,
                    maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, defaultPublishMode, announcementChannelName,
                    announcementChannelAvatarUrl, announcementChannelAvatarEmoji, officialTelegramChannelUsername,
                    officialTelegramSupportUsername, aiProvider, aiModel, aiThinkingLevel,
                    aiTimeoutMs, configuredSecrets, updatedAt, updatedBy, leaderboardTheme, "", "");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji) {
            this(minSupportedVersionCode, latestVersionCode, updateUrl, updateMessage, maintenanceMode,
                    maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, defaultPublishMode, announcementChannelName,
                    announcementChannelAvatarUrl, announcementChannelAvatarEmoji, officialTelegramChannelUsername,
                    officialTelegramSupportUsername, aiProvider, aiModel, aiThinkingLevel,
                    aiTimeoutMs, configuredSecrets, updatedAt, updatedBy, leaderboardTheme,
                    maintenanceAvatarUrl, maintenanceAvatarEmoji, "minimal_bold");
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                String maintenanceTimerStyle) {
            this(minSupportedVersionCode, latestVersionCode, updateUrl, updateMessage, maintenanceMode,
                    maintenanceMessage, maintenanceEta, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, defaultPublishMode, announcementChannelName,
                    announcementChannelAvatarUrl, announcementChannelAvatarEmoji, officialTelegramChannelUsername,
                    officialTelegramSupportUsername, aiProvider, aiModel, aiThinkingLevel,
                    aiTimeoutMs, configuredSecrets, updatedAt, updatedBy, leaderboardTheme,
                    maintenanceAvatarUrl, maintenanceAvatarEmoji, null, maintenanceTimerStyle);
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                List<String> maintenanceAvatarPool,
                String maintenanceTimerStyle) {
            this(minSupportedVersionCode, latestVersionCode, updateUrl, updateMessage, maintenanceMode,
                    maintenanceMessage, maintenanceEta, 0L, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, defaultPublishMode, announcementChannelName,
                    announcementChannelAvatarUrl, announcementChannelAvatarEmoji, officialTelegramChannelUsername,
                    officialTelegramSupportUsername, aiProvider, aiModel, aiThinkingLevel,
                    aiTimeoutMs, configuredSecrets, updatedAt, updatedBy, leaderboardTheme,
                    maintenanceAvatarUrl, maintenanceAvatarEmoji, maintenanceAvatarPool, maintenanceTimerStyle, true);
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartedAt,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                List<String> maintenanceAvatarPool,
                String maintenanceTimerStyle) {
            this(minSupportedVersionCode, latestVersionCode, updateUrl, updateMessage, maintenanceMode,
                    maintenanceMessage, maintenanceEta, maintenanceStartedAt, maintenanceStartAt, maintenanceEndAt,
                    maintenanceBannerType, maintenanceAdminBypass, defaultPublishMode, announcementChannelName,
                    announcementChannelAvatarUrl, announcementChannelAvatarEmoji, officialTelegramChannelUsername,
                    officialTelegramSupportUsername, aiProvider, aiModel, aiThinkingLevel,
                    aiTimeoutMs, configuredSecrets, updatedAt, updatedBy, leaderboardTheme,
                    maintenanceAvatarUrl, maintenanceAvatarEmoji, maintenanceAvatarPool, maintenanceTimerStyle, true);
        }

        public AppConfigModel(
                int minSupportedVersionCode,
                int latestVersionCode,
                String updateUrl,
                String updateMessage,
                boolean maintenanceMode,
                String maintenanceMessage,
                String maintenanceEta,
                long maintenanceStartedAt,
                long maintenanceStartAt,
                long maintenanceEndAt,
                String maintenanceBannerType,
                boolean maintenanceAdminBypass,
                String defaultPublishMode,
                String announcementChannelName,
                String announcementChannelAvatarUrl,
                String announcementChannelAvatarEmoji,
                String officialTelegramChannelUsername,
                String officialTelegramSupportUsername,
                String aiProvider,
                String aiModel,
                String aiThinkingLevel,
                int aiTimeoutMs,
                Map<String, Boolean> configuredSecrets,
                long updatedAt,
                String updatedBy,
                org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme leaderboardTheme,
                String maintenanceAvatarUrl,
                String maintenanceAvatarEmoji,
                List<String> maintenanceAvatarPool,
                String maintenanceTimerStyle,
                boolean showLeaderboardRankDelta) {
            this.minSupportedVersionCode = Math.max(1, minSupportedVersionCode);
            this.latestVersionCode = Math.max(this.minSupportedVersionCode, latestVersionCode);
            this.updateUrl = updateUrl != null ? updateUrl.trim() : "";
            this.updateMessage = updateMessage != null ? updateMessage.trim() : "";
            this.maintenanceMode = maintenanceMode;
            this.maintenanceMessage = maintenanceMessage != null ? maintenanceMessage : "";
            this.maintenanceEta = maintenanceEta != null ? maintenanceEta.trim() : "";
            this.maintenanceStartedAt = Math.max(0L, maintenanceStartedAt);
            this.maintenanceStartAt = Math.max(0L, maintenanceStartAt);
            this.maintenanceEndAt = Math.max(0L, maintenanceEndAt);
            String cleanBannerType = maintenanceBannerType != null ? maintenanceBannerType.trim().toLowerCase(Locale.US) : "info";
            this.maintenanceBannerType = "warning".equals(cleanBannerType) ? "warning" : "info";
            this.maintenanceTimerStyle = org.telegram.ui.eve.auth.EveBackendClient.normalizeMaintenanceTimerStyle(maintenanceTimerStyle);
            this.maintenanceAdminBypass = maintenanceAdminBypass;
            this.maintenanceAvatarUrl = maintenanceAvatarUrl != null ? maintenanceAvatarUrl.trim() : "";
            String cleanSingleEmoji = maintenanceAvatarEmoji != null ? maintenanceAvatarEmoji.trim() : "";
            this.maintenanceAvatarPool = org.telegram.ui.eve.auth.EveBackendClient.AppConfigResult.normalizeMaintenanceAvatarPool(
                    maintenanceAvatarPool, cleanSingleEmoji);
            this.maintenanceAvatarEmoji = !cleanSingleEmoji.isEmpty()
                    ? cleanSingleEmoji
                    : (!this.maintenanceAvatarPool.isEmpty() ? this.maintenanceAvatarPool.get(0) : "");
            this.defaultPublishMode = defaultPublishMode != null && !defaultPublishMode.isEmpty() ? defaultPublishMode : "draft";
            this.announcementChannelName = announcementChannelName != null && !announcementChannelName.trim().isEmpty()
                    ? announcementChannelName.trim() : "Announcements";
            this.announcementChannelAvatarUrl = announcementChannelAvatarUrl != null ? announcementChannelAvatarUrl.trim() : "";
            this.announcementChannelAvatarEmoji = announcementChannelAvatarEmoji != null ? announcementChannelAvatarEmoji.trim() : "";
            this.officialTelegramChannelUsername = officialTelegramChannelUsername != null ? officialTelegramChannelUsername.trim() : "";
            this.officialTelegramSupportUsername = officialTelegramSupportUsername != null ? officialTelegramSupportUsername.trim() : "";
            this.aiProvider = "gemini";
            this.aiModel = normalizeGeminiModel(aiModel);
            this.aiThinkingLevel = normalizeThinkingLevel(aiThinkingLevel);
            this.aiTimeoutMs = Math.max(5000, Math.min(90000, aiTimeoutMs > 0 ? aiTimeoutMs : 45000));

            LinkedHashMap<String, Boolean> secrets = new LinkedHashMap<>();
            if (configuredSecrets != null) {
                secrets.putAll(configuredSecrets);
            }
            this.configuredSecrets = Collections.unmodifiableMap(secrets);
            this.updatedAt = Math.max(0L, updatedAt);
            this.updatedBy = updatedBy != null ? updatedBy.trim() : "";
            this.leaderboardTheme = leaderboardTheme != null
                    ? leaderboardTheme
                    : org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY;
            this.showLeaderboardRankDelta = showLeaderboardRankDelta;
        }

        public static boolean isMinimalThinkingUnsupportedModel(String model) {
            if (model == null) return false;
            String clean = model.trim().toLowerCase(Locale.US);
            return clean.equals("gemini-3.8-flash")
                    || clean.startsWith("gemini-3.8-flash-")
                    || clean.equals("gemini-3.7-flash")
                    || clean.startsWith("gemini-3.7-flash-")
                    || clean.equals("gemini-4")
                    || clean.startsWith("gemini-4-")
                    || clean.startsWith("gemini-4.");
        }

        public static String normalizeGeminiModel(String rawModel) {
            if (rawModel == null) return "";
            String clean = rawModel.trim();
            if (clean.isEmpty() || clean.length() > 160 || clean.contains("/") || clean.matches(".*\\s.*")) {
                return "";
            }
            String lower = clean.toLowerCase(Locale.US);
            if (!lower.startsWith("gemini-") || lower.startsWith("gemini-2.0") || lower.startsWith("gemini-2.5")) {
                return "";
            }
            return clean;
        }

        public static String normalizeThinkingLevel(String rawLevel) {
            String clean = rawLevel != null ? rawLevel.trim().toLowerCase(Locale.US) : "";
            if ("minimal".equals(clean) || "low".equals(clean) || "medium".equals(clean) || "high".equals(clean)) {
                return clean;
            }
            return "medium";
        }

        public static String resolveEffectiveThinkingLevel(String model, String requested) {
            String normalized = normalizeThinkingLevel(requested);
            if ("minimal".equals(normalized) && isMinimalThinkingUnsupportedModel(model)) {
                return "low";
            }
            return normalized;
        }

        public boolean hasConfiguredSecret(String provider) {
            Boolean val = configuredSecrets.get(provider);
            return val != null && val;
        }

        public static AppConfigModel fromJson(JSONObject data) {
            return EveAdminSystemModels.parseAppConfig(data);
        }
    }

    public static final class PremiumUserItem {
        public final String userId;
        public final String email;
        public final String displayName;
        public final String planName;
        public final long expiresAt;
        public final long activatedAt;
        public final boolean isLifetime;
        public final String status;
        public final String source;
        public final boolean active;

        public PremiumUserItem(String userId, String email, String displayName, String planName, long expiresAt, boolean active) {
            this(userId, email, displayName, planName, expiresAt, 0L, false, active ? "ACTIVE" : "EXPIRED", "PAYMENT", active);
        }

        public PremiumUserItem(
                String userId,
                String email,
                String displayName,
                String planName,
                long expiresAt,
                long activatedAt,
                boolean isLifetime,
                String status,
                String source,
                boolean active) {
            this.userId = userId != null ? userId : "";
            this.email = email != null ? email : "";
            this.displayName = displayName != null ? displayName : "";
            this.planName = planName != null ? planName : "";
            this.expiresAt = expiresAt;
            this.activatedAt = Math.max(0L, activatedAt);
            this.isLifetime = isLifetime;
            this.status = status != null && !status.trim().isEmpty() ? status.trim().toUpperCase(Locale.US) : (active ? "ACTIVE" : "EXPIRED");
            this.source = source != null ? source : "";
            this.active = active;
        }

        public static List<PremiumUserItem> parseList(JSONArray arr) {
            return EveAdminRevenueModels.parsePremiumUserList(arr);
        }
    }

    public static final class AuditLogPage {
        public final List<AuditLogEntry> entries;
        @Nullable public final String nextCursor;
        public final boolean hasMore;

        public AuditLogPage(List<AuditLogEntry> entries, @Nullable String nextCursor, boolean hasMore) {
            this.entries = entries != null ? entries : Collections.emptyList();
            this.nextCursor = nextCursor != null && !nextCursor.trim().isEmpty() ? nextCursor.trim() : null;
            this.hasMore = hasMore;
        }
    }

    public static final class SystemServiceStatus {
        public final String name;
        public final String status;
        public final String detail;
        public final long latencyMs;
        public final long checkedAt;

        public SystemServiceStatus(String name, String status, String detail) {
            this(name, status, detail, -1L, 0L);
        }

        public SystemServiceStatus(String name, String status, String detail, long latencyMs, long checkedAt) {
            this.name = name;
            this.status = status != null ? status : "unknown";
            this.detail = detail != null ? detail : "";
            this.latencyMs = latencyMs;
            this.checkedAt = Math.max(0L, checkedAt);
        }
    }

    public static final class DeploymentStatus {
        public final String workerVersion;
        public final String latestMigration;
        public final int appliedMigrationsCount;
        public final String activeAiModel;
        public final String activeAiThinkingLevel;
        public final long checkedAt;

        public DeploymentStatus(
                String workerVersion,
                String latestMigration,
                int appliedMigrationsCount,
                String activeAiModel,
                String activeAiThinkingLevel,
                long checkedAt) {
            this.workerVersion = workerVersion != null && !workerVersion.trim().isEmpty() ? workerVersion.trim() : "live";
            this.latestMigration = latestMigration != null ? latestMigration.trim() : "";
            this.appliedMigrationsCount = Math.max(0, appliedMigrationsCount);
            this.activeAiModel = activeAiModel != null ? activeAiModel.trim() : "";
            this.activeAiThinkingLevel = activeAiThinkingLevel != null ? activeAiThinkingLevel.trim() : "medium";
            this.checkedAt = Math.max(0L, checkedAt);
        }

        public static DeploymentStatus fromJson(JSONObject obj) {
            return EveAdminSystemModels.parseDeploymentStatus(obj);
        }
    }

    public static final class SystemHealthBundle {
        public final List<SystemServiceStatus> services;
        @Nullable public final DeploymentStatus deployment;

        public SystemHealthBundle(List<SystemServiceStatus> services, @Nullable DeploymentStatus deployment) {
            this.services = services != null ? services : Collections.emptyList();
            this.deployment = deployment;
        }
    }

    public static final class OperationTimelineEntry {
        public final String id;
        public final String category;
        public final String severity;
        public final String title;
        public final String subtitle;
        public final long timestamp;
        public final String actorOrSource;
        public final String targetId;

        public OperationTimelineEntry(
                String id,
                String category,
                String severity,
                String title,
                String subtitle,
                long timestamp,
                String actorOrSource,
                String targetId) {
            this.id = id != null ? id : "";
            this.category = category != null ? category : "admin_action";
            this.severity = severity != null ? severity : "info";
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
            this.timestamp = Math.max(0L, timestamp);
            this.actorOrSource = actorOrSource != null ? actorOrSource : "";
            this.targetId = targetId != null ? targetId : "";
        }

        public static List<OperationTimelineEntry> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseOperationTimelineList(arr);
        }
    }

    public static final class GenerationJobItem {
        public final String id;
        public final String examId;
        public final String status;
        public final boolean retryable;
        public final String errorCategory;
        public final long startedAt;

        public GenerationJobItem(String id, String examId, String status, boolean retryable, String errorCategory, long startedAt) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.status = status != null ? status : "";
            this.retryable = retryable;
            this.errorCategory = errorCategory != null ? errorCategory : "";
            this.startedAt = startedAt;
        }

        public static List<GenerationJobItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseGenerationJobList(arr);
        }
    }

    public static final class GlobalSearchResult {
        public final String query;
        public final List<AdminStudentItem> students;
        public final List<AdminExamItem> exams;
        public final List<AdminGeneratedTestItem> generatedTests;
        public final List<AdminQuestionItem> questions;
        public final List<BroadcastItem> broadcasts;

        public GlobalSearchResult(
                String query,
                List<AdminStudentItem> students,
                List<AdminExamItem> exams,
                List<AdminGeneratedTestItem> generatedTests,
                List<AdminQuestionItem> questions,
                List<BroadcastItem> broadcasts) {
            this.query = query != null ? query : "";
            this.students = students != null ? students : Collections.emptyList();
            this.exams = exams != null ? exams : Collections.emptyList();
            this.generatedTests = generatedTests != null ? generatedTests : Collections.emptyList();
            this.questions = questions != null ? questions : Collections.emptyList();
            this.broadcasts = broadcasts != null ? broadcasts : Collections.emptyList();
        }

        public static GlobalSearchResult fromJson(JSONObject data) {
            return EveAdminSystemModels.parseGlobalSearchResult(data);
        }
    }

    public static final class ModerationInboxItem {
        public final String id;
        public final String kind;
        public final String status;
        public final String title;
        public final String snippet;
        public final String reason;
        public final String comment;
        public final String studentEmail;
        public final String studentName;
        public final String questionId;
        public final String examId;
        public final String examName;
        public final String adminReply;
        public final long timestamp;

        public ModerationInboxItem(
                String id,
                String kind,
                String status,
                String title,
                String snippet,
                String reason,
                String comment,
                String studentEmail,
                String studentName,
                String questionId,
                String examId,
                String examName,
                String adminReply,
                long timestamp) {
            this.id = id != null ? id : "";
            this.kind = kind != null ? kind : "report";
            this.status = status != null ? status : "new";
            this.title = title != null ? title : "";
            this.snippet = snippet != null ? snippet : "";
            this.reason = reason != null ? reason : "";
            this.comment = comment != null ? comment : "";
            this.studentEmail = studentEmail != null ? studentEmail : "";
            this.studentName = studentName != null ? studentName : "";
            this.questionId = questionId != null ? questionId : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.adminReply = adminReply != null ? adminReply : "";
            this.timestamp = timestamp;
        }

        public boolean isReport() {
            return "report".equalsIgnoreCase(kind);
        }

        public static List<ModerationInboxItem> parseList(JSONArray arr) {
            return EveAdminContentModels.parseModerationInboxList(arr);
        }
    }

    public static final class GenerationErrorItem {
        public final String examId;
        public final String examName;
        public final String category;
        public final String status;
        public final String error;
        public final long timestamp;

        public GenerationErrorItem(String examId, String examName, String category, String status, String error, long timestamp) {
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.category = category != null ? category : "";
            this.status = status != null ? status : "";
            this.error = error != null ? error : "";
            this.timestamp = timestamp;
        }
    }

    public static final class IncidentsBoardData {
        public final int openCrashesCount;
        public final List<CrashSignatureItem> topCrashes;
        public final int apiCalls;
        public final int apiSuccessCalls;
        public final int apiFailedCalls;
        public final String apiYearMonth;
        public final long cronLastRunAt;
        public final String cronLastStatus;
        public final String cronLastMessage;
        public final int autoGenExamsCount;
        public final int pendingScheduledBroadcasts;
        public final int staleLeasesCount;
        public final List<GenerationErrorItem> generationErrors;
        public final List<GenerationJobItem> failedJobs;

        public IncidentsBoardData(
                int openCrashesCount,
                List<CrashSignatureItem> topCrashes,
                int apiCalls,
                int apiSuccessCalls,
                int apiFailedCalls,
                String apiYearMonth,
                long cronLastRunAt,
                String cronLastStatus,
                String cronLastMessage,
                int autoGenExamsCount,
                int pendingScheduledBroadcasts,
                int staleLeasesCount,
                List<GenerationErrorItem> generationErrors,
                List<GenerationJobItem> failedJobs) {
            this.openCrashesCount = Math.max(0, openCrashesCount);
            this.topCrashes = topCrashes != null ? topCrashes : Collections.emptyList();
            this.apiCalls = Math.max(0, apiCalls);
            this.apiSuccessCalls = Math.max(0, apiSuccessCalls);
            this.apiFailedCalls = Math.max(0, apiFailedCalls);
            this.apiYearMonth = apiYearMonth != null ? apiYearMonth : "";
            this.cronLastRunAt = cronLastRunAt;
            this.cronLastStatus = cronLastStatus != null ? cronLastStatus : "idle";
            this.cronLastMessage = cronLastMessage != null ? cronLastMessage : "";
            this.autoGenExamsCount = Math.max(0, autoGenExamsCount);
            this.pendingScheduledBroadcasts = Math.max(0, pendingScheduledBroadcasts);
            this.staleLeasesCount = Math.max(0, staleLeasesCount);
            this.generationErrors = generationErrors != null ? generationErrors : Collections.emptyList();
            this.failedJobs = failedJobs != null ? failedJobs : Collections.emptyList();
        }

        public static IncidentsBoardData fromJson(JSONObject data) {
            return EveAdminSystemModels.parseIncidentsBoard(data);
        }
    }

    public static final class CsvExportBundle {
        public final String type;
        public final String filename;
        public final String csv;
        public final int rowCount;

        public CsvExportBundle(String type, String filename, String csv, int rowCount) {
            this.type = type != null ? type : "";
            this.filename = filename != null ? filename : "export.csv";
            this.csv = csv != null ? csv : "";
            this.rowCount = Math.max(0, rowCount);
        }

        public static CsvExportBundle fromJson(JSONObject data) {
            return EveAdminSystemModels.parseCsvExportBundle(data);
        }
    }

    public static final class WeakTopicItem {
        public final String topic;
        public final int totalAnswers;
        public final int correctCount;
        public final int wrongCount;
        public final int unattemptedCount;
        public final double accuracyPct;
        public final double wrongRatePct;
        public final double avgTimeSeconds;

        public WeakTopicItem(
                String topic,
                int totalAnswers,
                int correctCount,
                int wrongCount,
                int unattemptedCount,
                double accuracyPct,
                double wrongRatePct,
                double avgTimeSeconds) {
            this.topic = topic != null && !topic.trim().isEmpty() ? topic : "General";
            this.totalAnswers = Math.max(0, totalAnswers);
            this.correctCount = Math.max(0, correctCount);
            this.wrongCount = Math.max(0, wrongCount);
            this.unattemptedCount = Math.max(0, unattemptedCount);
            this.accuracyPct = Math.max(0.0, accuracyPct);
            this.wrongRatePct = Math.max(0.0, wrongRatePct);
            this.avgTimeSeconds = Math.max(0.0, avgTimeSeconds);
        }

        public static List<WeakTopicItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseWeakTopicsList(arr);
        }
    }

    public static final class ExamFunnelItem {
        public final String examId;
        public final String examName;
        public final int sessionsStarted;
        public final int completedAttempts;
        public final double completionRatePct;

        public ExamFunnelItem(
                String examId,
                String examName,
                int sessionsStarted,
                int completedAttempts,
                double completionRatePct) {
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.sessionsStarted = Math.max(0, sessionsStarted);
            this.completedAttempts = Math.max(0, completedAttempts);
            this.completionRatePct = Math.max(0.0, completionRatePct);
        }
    }

    public static final class FunnelAnalyticsData {
        public final int totalUsers;
        public final int totalStudents;
        public final int studentsStarted;
        public final int studentsCompleted;
        public final int repeatStudents;
        public final int activeStudents7d;
        public final int activeStudents30d;
        public final int totalSessionsStarted;
        public final int totalCompletedAttempts;
        public final int abandonedSessions;
        public final double activationRatePct;
        public final double sessionCompletionRatePct;
        public final double repeatAttemptRatePct;
        public final double retention7dPct;
        public final double retention30dPct;
        public final List<ExamFunnelItem> perExamFunnel;

        public FunnelAnalyticsData(
                int totalUsers,
                int totalStudents,
                int studentsStarted,
                int studentsCompleted,
                int repeatStudents,
                int activeStudents7d,
                int activeStudents30d,
                int totalSessionsStarted,
                int totalCompletedAttempts,
                int abandonedSessions,
                double activationRatePct,
                double sessionCompletionRatePct,
                double repeatAttemptRatePct,
                double retention7dPct,
                double retention30dPct) {
            this(totalUsers, totalStudents, studentsStarted, studentsCompleted, repeatStudents,
                    activeStudents7d, activeStudents30d, totalSessionsStarted, totalCompletedAttempts,
                    abandonedSessions, activationRatePct, sessionCompletionRatePct, repeatAttemptRatePct,
                    retention7dPct, retention30dPct, Collections.emptyList());
        }

        public FunnelAnalyticsData(
                int totalUsers,
                int totalStudents,
                int studentsStarted,
                int studentsCompleted,
                int repeatStudents,
                int activeStudents7d,
                int activeStudents30d,
                int totalSessionsStarted,
                int totalCompletedAttempts,
                int abandonedSessions,
                double activationRatePct,
                double sessionCompletionRatePct,
                double repeatAttemptRatePct,
                double retention7dPct,
                double retention30dPct,
                List<ExamFunnelItem> perExamFunnel) {
            this.totalUsers = Math.max(0, totalUsers);
            this.totalStudents = Math.max(0, totalStudents);
            this.studentsStarted = Math.max(0, studentsStarted);
            this.studentsCompleted = Math.max(0, studentsCompleted);
            this.repeatStudents = Math.max(0, repeatStudents);
            this.activeStudents7d = Math.max(0, activeStudents7d);
            this.activeStudents30d = Math.max(0, activeStudents30d);
            this.totalSessionsStarted = Math.max(0, totalSessionsStarted);
            this.totalCompletedAttempts = Math.max(0, totalCompletedAttempts);
            this.abandonedSessions = Math.max(0, abandonedSessions);
            this.activationRatePct = Math.max(0.0, activationRatePct);
            this.sessionCompletionRatePct = Math.max(0.0, sessionCompletionRatePct);
            this.repeatAttemptRatePct = Math.max(0.0, repeatAttemptRatePct);
            this.retention7dPct = Math.max(0.0, retention7dPct);
            this.retention30dPct = Math.max(0.0, retention30dPct);
            this.perExamFunnel = perExamFunnel != null ? perExamFunnel : Collections.emptyList();
        }

        public static FunnelAnalyticsData fromJson(JSONObject data) {
            return EveAdminSystemModels.parseFunnelAnalytics(data);
        }
    }

    public static final class QuestionQualityItem {
        public final String questionId;
        public final String examId;
        public final String examName;
        public final int questionNumber;
        public final String questionText;
        public final String topic;
        public final int attempts;
        public final int wrongCount;
        public final int unattemptedCount;
        public final double accuracyPct;
        public final double errorRatePct;
        public final double skipRatePct;
        public final double avgTimeSeconds;
        public final int reportCount;
        public final int openReportCount;
        public final String flagsSummary;
        public final double severityScore;

        public QuestionQualityItem(
                String questionId,
                String examId,
                String examName,
                int questionNumber,
                String questionText,
                String topic,
                int attempts,
                int wrongCount,
                int unattemptedCount,
                double accuracyPct,
                double errorRatePct,
                double skipRatePct,
                double avgTimeSeconds,
                int reportCount,
                int openReportCount,
                String flagsSummary,
                double severityScore) {
            this.questionId = questionId != null ? questionId : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.questionNumber = Math.max(0, questionNumber);
            this.questionText = questionText != null ? questionText : "";
            this.topic = topic != null && !topic.trim().isEmpty() ? topic : "General";
            this.attempts = Math.max(0, attempts);
            this.wrongCount = Math.max(0, wrongCount);
            this.unattemptedCount = Math.max(0, unattemptedCount);
            this.accuracyPct = Math.max(0.0, accuracyPct);
            this.errorRatePct = Math.max(0.0, errorRatePct);
            this.skipRatePct = Math.max(0.0, skipRatePct);
            this.avgTimeSeconds = Math.max(0.0, avgTimeSeconds);
            this.reportCount = Math.max(0, reportCount);
            this.openReportCount = Math.max(0, openReportCount);
            this.flagsSummary = flagsSummary != null ? flagsSummary : "";
            this.severityScore = Math.max(0.0, severityScore);
        }

        public static List<QuestionQualityItem> parseList(JSONArray arr) {
            return EveAdminSystemModels.parseQuestionQualityList(arr);
        }
    }

    public static final class GapExamItem {
        public final String id;
        public final String examName;
        public final String category;
        public final String detail;

        public GapExamItem(String id, String examName, String category, String detail) {
            this.id = id != null ? id : "";
            this.examName = examName != null ? examName : "";
            this.category = category != null ? category : "Other";
            this.detail = detail != null ? detail : "";
        }
    }

    public static final class ContentGapsData {
        public final int totalActiveExams;
        public final int missingSyllabusCount;
        public final int zeroQuestionBankCount;
        public final int failedGenerationCount;
        public final int zeroAttemptsCount;
        public final int pendingReviewTestsCount;
        public final List<GapExamItem> missingSyllabus;
        public final List<GapExamItem> zeroQuestionBank;
        public final List<GapExamItem> failedGeneration;
        public final List<GapExamItem> zeroAttempts;

        public ContentGapsData(
                int totalActiveExams,
                int missingSyllabusCount,
                int zeroQuestionBankCount,
                int failedGenerationCount,
                int zeroAttemptsCount,
                int pendingReviewTestsCount,
                List<GapExamItem> missingSyllabus,
                List<GapExamItem> zeroQuestionBank,
                List<GapExamItem> failedGeneration,
                List<GapExamItem> zeroAttempts) {
            this.totalActiveExams = Math.max(0, totalActiveExams);
            this.missingSyllabusCount = Math.max(0, missingSyllabusCount);
            this.zeroQuestionBankCount = Math.max(0, zeroQuestionBankCount);
            this.failedGenerationCount = Math.max(0, failedGenerationCount);
            this.zeroAttemptsCount = Math.max(0, zeroAttemptsCount);
            this.pendingReviewTestsCount = Math.max(0, pendingReviewTestsCount);
            this.missingSyllabus = missingSyllabus != null ? missingSyllabus : Collections.emptyList();
            this.zeroQuestionBank = zeroQuestionBank != null ? zeroQuestionBank : Collections.emptyList();
            this.failedGeneration = failedGeneration != null ? failedGeneration : Collections.emptyList();
            this.zeroAttempts = zeroAttempts != null ? zeroAttempts : Collections.emptyList();
        }

        public static ContentGapsData fromJson(JSONObject data) {
            return EveAdminSystemModels.parseContentGaps(data);
        }
    }

    public static final class DailyRevenuePoint {
        public final String date;
        public final long revenueInr;
        public final int paidCount;

        public DailyRevenuePoint(String date, long revenueInr, int paidCount) {
            this.date = date != null ? date : "";
            this.revenueInr = Math.max(0L, revenueInr);
            this.paidCount = Math.max(0, paidCount);
        }
    }

    public static final class RevenueAnalyticsData {
        public final String currency;
        public final long grossRevenueInr;
        public final long last7dRevenueInr;
        public final long last14dRevenueInr;
        public final long last30dRevenueInr;
        public final int totalOrders;
        public final int paidOrdersCount;
        public final int failedOrdersCount;
        public final int pendingOrdersCount;
        public final int refundedOrdersCount;
        public final double orderSuccessRatePct;
        public final int activeSubscribers;
        public final int lifetimeSubscribers;
        public final int expiringSoon7d;
        public final List<DailyRevenuePoint> daily14dBreakdown;

        public RevenueAnalyticsData(
                String currency,
                long grossRevenueInr,
                long last7dRevenueInr,
                long last30dRevenueInr,
                int totalOrders,
                int paidOrdersCount,
                int failedOrdersCount,
                int pendingOrdersCount,
                int refundedOrdersCount,
                double orderSuccessRatePct,
                int activeSubscribers,
                int lifetimeSubscribers,
                int expiringSoon7d) {
            this(currency, grossRevenueInr, last7dRevenueInr, last7dRevenueInr, last30dRevenueInr,
                    totalOrders, paidOrdersCount, failedOrdersCount, pendingOrdersCount, refundedOrdersCount,
                    orderSuccessRatePct, activeSubscribers, lifetimeSubscribers, expiringSoon7d, Collections.emptyList());
        }

        public RevenueAnalyticsData(
                String currency,
                long grossRevenueInr,
                long last7dRevenueInr,
                long last14dRevenueInr,
                long last30dRevenueInr,
                int totalOrders,
                int paidOrdersCount,
                int failedOrdersCount,
                int pendingOrdersCount,
                int refundedOrdersCount,
                double orderSuccessRatePct,
                int activeSubscribers,
                int lifetimeSubscribers,
                int expiringSoon7d,
                List<DailyRevenuePoint> daily14dBreakdown) {
            this.currency = currency != null && !currency.isEmpty() ? currency : "INR";
            this.grossRevenueInr = Math.max(0L, grossRevenueInr);
            this.last7dRevenueInr = Math.max(0L, last7dRevenueInr);
            this.last14dRevenueInr = Math.max(0L, last14dRevenueInr);
            this.last30dRevenueInr = Math.max(0L, last30dRevenueInr);
            this.totalOrders = Math.max(0, totalOrders);
            this.paidOrdersCount = Math.max(0, paidOrdersCount);
            this.failedOrdersCount = Math.max(0, failedOrdersCount);
            this.pendingOrdersCount = Math.max(0, pendingOrdersCount);
            this.refundedOrdersCount = Math.max(0, refundedOrdersCount);
            this.orderSuccessRatePct = Math.max(0.0, orderSuccessRatePct);
            this.activeSubscribers = Math.max(0, activeSubscribers);
            this.lifetimeSubscribers = Math.max(0, lifetimeSubscribers);
            this.expiringSoon7d = Math.max(0, expiringSoon7d);
            this.daily14dBreakdown = daily14dBreakdown != null ? daily14dBreakdown : Collections.emptyList();
        }

        public static RevenueAnalyticsData fromJson(JSONObject data) {
            return EveAdminSystemModels.parseRevenueAnalytics(data);
        }
    }
}
