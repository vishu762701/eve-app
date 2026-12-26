package org.telegram.ui.eve.exams;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable data contracts for EVE backend exams, published mock tests,
 * live player sessions, server-graded results, leaderboards, and broadcasts.
 */
public final class EveExamModels {

    private EveExamModels() {
    }

    public enum LoadState {
        LOADING,
        LOADED,
        EMPTY,
        AUTH_REQUIRED,
        ERROR
    }

    public static final class ExamSummary {
        public final String id;
        public final String examName;
        public final int timeLimitMinutes;
        public final String category;
        public final int questionCount;
        public final String testNumber;
        public final String negativeMarkingText;
        public final String parentExamId;
        public final String publishMode;
        public final long lastGenerationTimeMs;
        public final int liveTestCount;
        public final String nextTestLabel;
        public final int latestTestTimestampSec;
        public final boolean isPinned;
        public final String avatarUrl;
        public final String avatarEmoji;
        public final int avatarColor;
        public final String syllabusUrl;
        public final String syllabusFileName;
        public final Map<String, Double> cutoffs;
        public final int autoGenCount;
        public final String aiLanguage;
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
        public final double totalMarks;
        public final double marksPerQuestion;
        public final boolean omrFifthOptionEnabled;
        public final String blankPenaltyText;
        public final double disqualifyBlankPct;
        public final int extraMinutesForE;

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec) {
            this(id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, false, "", "", -1, "", "", null);
        }

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec,
                boolean isPinned) {
            this(id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, isPinned, "", "", -1, "", "", null);
        }

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec,
                boolean isPinned,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor) {
            this(id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, isPinned,
                    avatarUrl, avatarEmoji, avatarColor, "", "", null);
        }

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec,
                boolean isPinned,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String syllabusUrl,
                String syllabusFileName,
                Map<String, Double> cutoffs) {
            this(id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, isPinned,
                    avatarUrl, avatarEmoji, avatarColor, syllabusUrl, syllabusFileName, cutoffs, 1);
        }

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec,
                boolean isPinned,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String syllabusUrl,
                String syllabusFileName,
                Map<String, Double> cutoffs,
                int autoGenCount) {
            this(id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, isPinned,
                    avatarUrl, avatarEmoji, avatarColor, syllabusUrl, syllabusFileName,
                    cutoffs, autoGenCount, "bilingual");
        }

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec,
                boolean isPinned,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String syllabusUrl,
                String syllabusFileName,
                Map<String, Double> cutoffs,
                int autoGenCount,
                String aiLanguage) {
            this(id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, isPinned,
                    avatarUrl, avatarEmoji, avatarColor, syllabusUrl, syllabusFileName,
                    cutoffs, autoGenCount, aiLanguage,
                    liveTestCount, 0, "free", 0, "", true, true, true, true,
                    cutoffs != null && !cutoffs.isEmpty() ? "manual" : "off",
                    0, null, 30, Math.max(0, questionCount), 1.0, false, "0", 10.0, 0);
        }

        public ExamSummary(
                String id,
                String examName,
                int timeLimitMinutes,
                String category,
                int questionCount,
                String testNumber,
                String negativeMarkingText,
                String parentExamId,
                String publishMode,
                long lastGenerationTimeMs,
                int liveTestCount,
                String nextTestLabel,
                int latestTestTimestampSec,
                boolean isPinned,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String syllabusUrl,
                String syllabusFileName,
                Map<String, Double> cutoffs,
                int autoGenCount,
                String aiLanguage,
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
                double totalMarks,
                double marksPerQuestion,
                boolean omrFifthOptionEnabled,
                String blankPenaltyText,
                double disqualifyBlankPct,
                int extraMinutesForE) {
            this.id = id != null ? id : "";
            this.examName = examName != null ? examName : "";
            this.timeLimitMinutes = timeLimitMinutes;
            this.category = category != null && !category.trim().isEmpty() ? category.trim() : "General";
            this.questionCount = questionCount;
            this.testNumber = testNumber != null ? testNumber : "";
            this.negativeMarkingText = negativeMarkingText != null ? negativeMarkingText : "0";
            this.parentExamId = parentExamId != null ? parentExamId : "";
            this.publishMode = publishMode != null ? publishMode : "inherit";
            this.lastGenerationTimeMs = lastGenerationTimeMs;
            this.liveTestCount = Math.max(0, liveTestCount);
            this.nextTestLabel = nextTestLabel != null ? nextTestLabel : "";
            this.latestTestTimestampSec = Math.max(0, latestTestTimestampSec);
            this.isPinned = isPinned;
            this.avatarUrl = avatarUrl != null ? avatarUrl.trim() : "";
            this.avatarEmoji = avatarEmoji != null ? avatarEmoji.trim() : "";
            this.avatarColor = avatarColor;
            this.syllabusUrl = syllabusUrl != null ? syllabusUrl.trim() : "";
            this.syllabusFileName = syllabusFileName != null ? syllabusFileName.trim() : "";
            this.cutoffs = cutoffs != null && !cutoffs.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(cutoffs))
                    : Collections.emptyMap();
            this.autoGenCount = Math.max(1, Math.min(10, autoGenCount));
            String lang = aiLanguage != null ? aiLanguage.trim().toLowerCase() : "";
            this.aiLanguage = ("english".equals(lang) || "hindi".equals(lang) || "bilingual".equals(lang)) ? lang : "bilingual";
            this.totalTestCount = Math.max(this.liveTestCount, totalTestCount);
            this.subExamCount = Math.max(0, subExamCount);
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
            this.marksPerQuestion = marksPerQuestion > 0.0 ? marksPerQuestion : 1.0;
            this.totalMarks = totalMarks > 0.0 ? totalMarks : (Math.max(1, questionCount) * this.marksPerQuestion);
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            this.blankPenaltyText = blankPenaltyText != null && !blankPenaltyText.trim().isEmpty() ? blankPenaltyText.trim() : "0";
            this.disqualifyBlankPct = (disqualifyBlankPct >= 1.0 && disqualifyBlankPct <= 100.0) ? disqualifyBlankPct : 10.0;
            this.extraMinutesForE = omrFifthOptionEnabled ? Math.max(0, extraMinutesForE) : 0;
        }

        public ExamSummary withPinned(boolean nextPinned) {
            return new ExamSummary(
                    id, examName, timeLimitMinutes, category, questionCount, testNumber,
                    negativeMarkingText, parentExamId, publishMode, lastGenerationTimeMs,
                    liveTestCount, nextTestLabel, latestTestTimestampSec, nextPinned,
                    avatarUrl, avatarEmoji, avatarColor, syllabusUrl, syllabusFileName, cutoffs, autoGenCount, aiLanguage,
                    totalTestCount, subExamCount, accessRule, freeMockLimit, targetExamDate,
                    enableFullTests, enableTopicTests, enablePyqTests, enableLeaderboard,
                    cutoffMode, officialCutoffYear, officialCutoffs, autoCutoffMinSample,
                    totalMarks, marksPerQuestion, omrFifthOptionEnabled, blankPenaltyText, disqualifyBlankPct, extraMinutesForE);
        }

        public boolean isBilingual() {
            return "bilingual".equalsIgnoreCase(aiLanguage);
        }

        public boolean isHindiOnly() {
            return "hindi".equalsIgnoreCase(aiLanguage);
        }

        public boolean hasSyllabus() {
            return EvePdfHelper.isValidStoredSyllabusPdfRef(syllabusUrl);
        }

        public Double getCutoffForCategory(String studentCategory) {
            return lookupCategoryScore(cutoffs, studentCategory);
        }

        public Double getOfficialCutoffForCategory(String studentCategory) {
            return lookupCategoryScore(officialCutoffs, studentCategory);
        }

        public static Double lookupCategoryScore(@Nullable Map<String, Double> map, @Nullable String studentCategory) {
            if (map == null || map.isEmpty()) {
                return null;
            }
            String normalized = studentCategory != null ? studentCategory.trim() : "";
            for (Map.Entry<String, Double> entry : map.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(normalized)) {
                    return entry.getValue();
                }
            }
            if ("OBC (NCL)".equalsIgnoreCase(normalized) && map.containsKey("OBC")) {
                return map.get("OBC");
            }
            if ("OBC".equalsIgnoreCase(normalized) && map.containsKey("OBC (NCL)")) {
                return map.get("OBC (NCL)");
            }
            if ("MBC".equalsIgnoreCase(normalized) && map.containsKey("MBC (NCL)")) {
                return map.get("MBC (NCL)");
            }
            return map.get("General");
        }

        public boolean isMainExam() {
            return parentExamId.trim().isEmpty();
        }

        public static boolean isHiddenPublishMode(@Nullable String mode) {
            String m = mode != null ? mode.trim() : "";
            return "paused".equalsIgnoreCase(m)
                    || "draft".equalsIgnoreCase(m)
                    || "archived".equalsIgnoreCase(m);
        }

        public boolean isHidden() {
            return isHiddenPublishMode(publishMode);
        }

        public boolean isPaused() {
            return isHidden();
        }
    }

    public static final class GeneratedTestSummary {
        public final String id;
        public final String examId;
        public final String examName;
        public final String testNumber;
        public final String title;
        public final long generatedAtMs;
        public final String status;
        public final int questionCount;
        public final long availableFromMs;
        public final String avatarUrl;
        public final String avatarEmoji;
        public final int avatarColor;
        public final String testKind;
        public final String topicId;
        public final String topicTitle;
        public final String cycleTag;
        public final int timeLimitMinutes;
        public final String reviewStatus;
        public final String difficulty;
        public final String difficultyMode;
        public final boolean hasCustomAvatar;
        public final String avatarSource;
        @Nullable public final EffectiveMarkingRules markingRules;
        public final int baseTimeLimitMinutes;
        public final int extraMinutesForE;
        public final int effectiveTimeLimitMinutes;
        public final int effectiveTimeLimitSeconds;
        public final boolean hasEffectiveDuration;
        public final boolean hasOmrFifthOptionOverride;
        public final boolean omrFifthOptionEnabled;
        public final String markingRulesError;

        public GeneratedTestSummary(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                long generatedAtMs,
                String status,
                int questionCount,
                long availableFromMs) {
            this(id, examId, examName, testNumber, title, generatedAtMs, status, questionCount, availableFromMs, "", "", -1);
        }

        public GeneratedTestSummary(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                long generatedAtMs,
                String status,
                int questionCount,
                long availableFromMs,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor) {
            this(id, examId, examName, testNumber, title, generatedAtMs, status, questionCount, availableFromMs,
                    avatarUrl, avatarEmoji, avatarColor, "full", "", "", "");
        }

        public GeneratedTestSummary(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                long generatedAtMs,
                String status,
                int questionCount,
                long availableFromMs,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String testKind,
                String topicId,
                String topicTitle,
                String cycleTag) {
            this(id, examId, examName, testNumber, title, generatedAtMs, status, questionCount, availableFromMs,
                    avatarUrl, avatarEmoji, avatarColor, testKind, topicId, topicTitle, cycleTag, 0, "");
        }

        public GeneratedTestSummary(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                long generatedAtMs,
                String status,
                int questionCount,
                long availableFromMs,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String testKind,
                String topicId,
                String topicTitle,
                String cycleTag,
                int timeLimitMinutes,
                String reviewStatus) {
            this(id, examId, examName, testNumber, title, generatedAtMs, status, questionCount, availableFromMs,
                    avatarUrl, avatarEmoji, avatarColor, testKind, topicId, topicTitle, cycleTag,
                    timeLimitMinutes, reviewStatus, "", "", false, "default");
        }

        public GeneratedTestSummary(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                long generatedAtMs,
                String status,
                int questionCount,
                long availableFromMs,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String testKind,
                String topicId,
                String topicTitle,
                String cycleTag,
                int timeLimitMinutes,
                String reviewStatus,
                String difficulty,
                String difficultyMode,
                boolean hasCustomAvatar,
                String avatarSource) {
            this(id, examId, examName, testNumber, title, generatedAtMs, status, questionCount, availableFromMs,
                    avatarUrl, avatarEmoji, avatarColor, testKind, topicId, topicTitle, cycleTag, timeLimitMinutes,
                    reviewStatus, difficulty, difficultyMode, hasCustomAvatar, avatarSource,
                    null, Math.max(0, timeLimitMinutes), 0, Math.max(0, timeLimitMinutes),
                    Math.max(0, timeLimitMinutes) * 60, false, false, false, "");
        }

        public GeneratedTestSummary(
                String id,
                String examId,
                String examName,
                String testNumber,
                String title,
                long generatedAtMs,
                String status,
                int questionCount,
                long availableFromMs,
                String avatarUrl,
                String avatarEmoji,
                int avatarColor,
                String testKind,
                String topicId,
                String topicTitle,
                String cycleTag,
                int timeLimitMinutes,
                String reviewStatus,
                String difficulty,
                String difficultyMode,
                boolean hasCustomAvatar,
                String avatarSource,
                @Nullable EffectiveMarkingRules markingRules,
                int baseTimeLimitMinutes,
                int extraMinutesForE,
                int effectiveTimeLimitMinutes,
                int effectiveTimeLimitSeconds,
                boolean hasEffectiveDuration,
                boolean hasOmrFifthOptionOverride,
                boolean omrFifthOptionEnabled,
                @Nullable String markingRulesError) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.testNumber = testNumber != null ? testNumber : "";
            this.title = title != null ? title : "";
            this.generatedAtMs = generatedAtMs;
            this.status = status != null ? status : "paused";
            this.questionCount = Math.max(0, questionCount);
            this.availableFromMs = availableFromMs;
            this.avatarUrl = avatarUrl != null ? avatarUrl.trim() : "";
            this.avatarEmoji = avatarEmoji != null ? avatarEmoji.trim() : "";
            this.avatarColor = avatarColor;
            this.topicId = topicId != null ? topicId.trim() : "";
            this.topicTitle = topicTitle != null ? topicTitle.trim() : "";
            this.testKind = normalizeTestKind(testKind, this.topicId);
            this.cycleTag = cycleTag != null ? cycleTag.trim() : "";
            this.timeLimitMinutes = Math.max(0, timeLimitMinutes);
            this.reviewStatus = reviewStatus != null ? reviewStatus.trim() : "";
            this.difficulty = difficulty != null ? difficulty.trim().toLowerCase(Locale.US) : "";
            this.difficultyMode = difficultyMode != null ? difficultyMode.trim().toLowerCase(Locale.US) : "";
            this.hasCustomAvatar = hasCustomAvatar;
            this.avatarSource = avatarSource != null && !avatarSource.trim().isEmpty()
                    ? avatarSource.trim().toLowerCase(Locale.US)
                    : (hasCustomAvatar ? "test" : "default");
            this.markingRules = markingRules;
            this.baseTimeLimitMinutes = Math.max(0, baseTimeLimitMinutes);
            this.extraMinutesForE = Math.max(0, extraMinutesForE);
            this.effectiveTimeLimitMinutes = Math.max(0, effectiveTimeLimitMinutes);
            this.effectiveTimeLimitSeconds = Math.max(0, effectiveTimeLimitSeconds);
            this.hasEffectiveDuration = hasEffectiveDuration;
            this.hasOmrFifthOptionOverride = hasOmrFifthOptionOverride;
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            this.markingRulesError = markingRulesError != null ? markingRulesError.trim() : "";
        }

        public static String normalizeTestKind(@Nullable String rawKind, @Nullable String topicId) {
            String k = rawKind != null ? rawKind.trim().toLowerCase(Locale.US) : "";
            if ("pyq".equals(k)) {
                return "pyq";
            }
            if ("topic".equals(k) || (topicId != null && !topicId.trim().isEmpty())) {
                return "topic";
            }
            return "full";
        }

        public boolean isPyq() {
            return "pyq".equalsIgnoreCase(testKind);
        }

        public boolean isTopicWise() {
            return "topic".equalsIgnoreCase(testKind);
        }

        public String getTestKindDisplayLabel() {
            if (isPyq()) return "PYQ";
            if (isTopicWise()) return "Topic-Wise";
            return "Full Mock";
        }

        public boolean isLive() {
            return "live".equalsIgnoreCase(status) || "published".equalsIgnoreCase(status);
        }

        public String getDisplayTitle() {
            if (!title.trim().isEmpty()) {
                return title.trim();
            }
            if (!testNumber.trim().isEmpty()) {
                return testNumber.trim();
            }
            return examName.trim().isEmpty() ? "Mock Test" : examName.trim();
        }
    }

    public static final class ExamCatalogResult {
        public final LoadState state;
        public final List<ExamSummary> exams;
        public final String errorMessage;

        public ExamCatalogResult(LoadState state, List<ExamSummary> exams, String errorMessage) {
            this.state = state != null ? state : LoadState.EMPTY;
            this.exams = exams != null ? Collections.unmodifiableList(exams) : Collections.emptyList();
            this.errorMessage = errorMessage != null ? errorMessage : "";
        }
    }

    public static final class TestQuestion {
        public final String id;
        public final String examId;
        public final int number;
        public final String questionText;
        public final String questionTextHi;
        public final String optionA;
        public final String optionB;
        public final String optionC;
        public final String optionD;
        public final String optionAHi;
        public final String optionBHi;
        public final String optionCHi;
        public final String optionDHi;
        public final String topic;
        public final String imageUrl;

        public TestQuestion(
                String id,
                String examId,
                int number,
                String questionText,
                String questionTextHi,
                String optionA,
                String optionB,
                String optionC,
                String optionD,
                String optionAHi,
                String optionBHi,
                String optionCHi,
                String optionDHi,
                String topic) {
            this(id, examId, number, questionText, questionTextHi,
                    optionA, optionB, optionC, optionD,
                    optionAHi, optionBHi, optionCHi, optionDHi,
                    topic, "");
        }

        public TestQuestion(
                String id,
                String examId,
                int number,
                String questionText,
                String questionTextHi,
                String optionA,
                String optionB,
                String optionC,
                String optionD,
                String optionAHi,
                String optionBHi,
                String optionCHi,
                String optionDHi,
                String topic,
                String imageUrl) {
            this.id = id != null ? id : "";
            this.examId = examId != null ? examId : "";
            this.number = number;
            this.questionText = questionText != null ? questionText : "";
            this.questionTextHi = questionTextHi != null ? questionTextHi : "";
            this.optionA = optionA != null ? optionA : "";
            this.optionB = optionB != null ? optionB : "";
            this.optionC = optionC != null ? optionC : "";
            this.optionD = optionD != null ? optionD : "";
            this.optionAHi = optionAHi != null ? optionAHi : "";
            this.optionBHi = optionBHi != null ? optionBHi : "";
            this.optionCHi = optionCHi != null ? optionCHi : "";
            this.optionDHi = optionDHi != null ? optionDHi : "";
            this.topic = topic != null ? topic.trim() : "";
            this.imageUrl = imageUrl != null ? imageUrl.trim() : "";
        }

        public boolean hasHindiVariant() {
            return !questionTextHi.trim().isEmpty()
                    || !optionAHi.trim().isEmpty()
                    || !optionBHi.trim().isEmpty()
                    || !optionCHi.trim().isEmpty()
                    || !optionDHi.trim().isEmpty();
        }

        public String getQuestionText(boolean preferHindi) {
            if (preferHindi && !questionTextHi.trim().isEmpty()) {
                return questionTextHi;
            }
            return questionText;
        }

        public String getOptionText(String letter, boolean preferHindi) {
            if ("A".equalsIgnoreCase(letter)) {
                return (preferHindi && !optionAHi.trim().isEmpty()) ? optionAHi : optionA;
            }
            if ("B".equalsIgnoreCase(letter)) {
                return (preferHindi && !optionBHi.trim().isEmpty()) ? optionBHi : optionB;
            }
            if ("C".equalsIgnoreCase(letter)) {
                return (preferHindi && !optionCHi.trim().isEmpty()) ? optionCHi : optionC;
            }
            if ("D".equalsIgnoreCase(letter)) {
                return (preferHindi && !optionDHi.trim().isEmpty()) ? optionDHi : optionD;
            }
            return "";
        }
    }

    public static final class EffectiveMarkingRules {
        public final boolean hasSnapshot;
        public final boolean malformed;
        public final String validationError;
        public final int questionCount;
        public final boolean hasQuestionCount;
        public final double totalMarks;
        public final boolean hasTotalMarks;
        public final int marksPerQuestionNum;
        public final int marksPerQuestionDen;
        public final boolean hasMarksPerQuestion;
        public final int wrongPenaltyNum;
        public final int wrongPenaltyDen;
        public final String wrongPenaltyText;
        public final boolean hasWrongPenalty;
        public final int explicitEPenaltyNum;
        public final int explicitEPenaltyDen;
        public final String explicitEPenaltyText;
        public final boolean hasExplicitEPenalty;
        public final int blankPenaltyNum;
        public final int blankPenaltyDen;
        public final String blankPenaltyText;
        public final boolean hasBlankPenalty;
        public final boolean omrFifthOptionEnabled;
        public final boolean hasOmrFifthOptionEnabled;
        public final int extraMinutesForE;
        public final boolean hasExtraMinutesForE;
        public final double disqualifyBlankPct;
        public final boolean hasDisqualifyBlankPct;

        public EffectiveMarkingRules(
                boolean hasSnapshot,
                boolean malformed,
                @Nullable String validationError,
                int questionCount,
                boolean hasQuestionCount,
                double totalMarks,
                boolean hasTotalMarks,
                int marksPerQuestionNum,
                int marksPerQuestionDen,
                boolean hasMarksPerQuestion,
                int wrongPenaltyNum,
                int wrongPenaltyDen,
                @Nullable String wrongPenaltyText,
                boolean hasWrongPenalty,
                int explicitEPenaltyNum,
                int explicitEPenaltyDen,
                @Nullable String explicitEPenaltyText,
                boolean hasExplicitEPenalty,
                int blankPenaltyNum,
                int blankPenaltyDen,
                @Nullable String blankPenaltyText,
                boolean hasBlankPenalty,
                boolean omrFifthOptionEnabled,
                boolean hasOmrFifthOptionEnabled,
                int extraMinutesForE,
                boolean hasExtraMinutesForE,
                double disqualifyBlankPct,
                boolean hasDisqualifyBlankPct) {
            this.hasSnapshot = hasSnapshot;
            this.malformed = malformed;
            this.validationError = validationError != null ? validationError.trim() : "";
            this.questionCount = Math.max(0, questionCount);
            this.hasQuestionCount = hasQuestionCount;
            this.totalMarks = totalMarks;
            this.hasTotalMarks = hasTotalMarks;
            this.marksPerQuestionNum = marksPerQuestionNum;
            this.marksPerQuestionDen = marksPerQuestionDen;
            this.hasMarksPerQuestion = hasMarksPerQuestion;
            this.wrongPenaltyNum = wrongPenaltyNum;
            this.wrongPenaltyDen = wrongPenaltyDen;
            this.wrongPenaltyText = normalizePenaltyLabel(wrongPenaltyText, wrongPenaltyNum, wrongPenaltyDen);
            this.hasWrongPenalty = hasWrongPenalty;
            this.explicitEPenaltyNum = explicitEPenaltyNum;
            this.explicitEPenaltyDen = explicitEPenaltyDen;
            this.explicitEPenaltyText = normalizePenaltyLabel(explicitEPenaltyText, explicitEPenaltyNum, explicitEPenaltyDen);
            this.hasExplicitEPenalty = hasExplicitEPenalty;
            this.blankPenaltyNum = blankPenaltyNum;
            this.blankPenaltyDen = blankPenaltyDen;
            this.blankPenaltyText = normalizePenaltyLabel(blankPenaltyText, blankPenaltyNum, blankPenaltyDen);
            this.hasBlankPenalty = hasBlankPenalty;
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            this.hasOmrFifthOptionEnabled = hasOmrFifthOptionEnabled;
            this.extraMinutesForE = (hasOmrFifthOptionEnabled && !omrFifthOptionEnabled) ? 0 : Math.max(0, extraMinutesForE);
            this.hasExtraMinutesForE = hasExtraMinutesForE;
            this.disqualifyBlankPct = disqualifyBlankPct;
            this.hasDisqualifyBlankPct = hasDisqualifyBlankPct;
        }

        private static String normalizePenaltyLabel(@Nullable String text, int num, int den) {
            if (text != null && !text.trim().isEmpty()) {
                return text.trim();
            }
            if (den > 0 && num >= 0) {
                if (num == 0) return "0";
                return den == 1 ? String.valueOf(num) : (num + "/" + den);
            }
            return "0";
        }

        public static boolean isZeroPenaltyText(@Nullable String raw) {
            if (raw == null) return false;
            String t = raw.trim().toLowerCase(java.util.Locale.US);
            if (t.isEmpty()) return false;
            if ("0".equals(t) || "0.0".equals(t) || "0.00".equals(t) || "0/1".equals(t) || "none".equals(t)) {
                return true;
            }
            if (t.contains("/")) {
                String[] parts = t.split("/");
                if (parts.length == 2) {
                    try {
                        double n = Double.parseDouble(parts[0].trim());
                        double d = Double.parseDouble(parts[1].trim());
                        return d > 0.0 && Math.abs(n) < 1e-12;
                    } catch (Throwable ignored) {
                        return false;
                    }
                }
                return false;
            }
            try {
                double v = Double.parseDouble(t);
                return !Double.isNaN(v) && !Double.isInfinite(v) && Math.abs(v) < 1e-12;
            } catch (Throwable ignored) {
                return false;
            }
        }

        public static boolean hasNonZeroPenaltyText(@Nullable String raw) {
            return raw != null && !raw.trim().isEmpty() && !isZeroPenaltyText(raw);
        }

        public double getMarksPerQuestion() {
            if (hasMarksPerQuestion && marksPerQuestionDen > 0 && marksPerQuestionNum > 0) {
                return (double) marksPerQuestionNum / (double) marksPerQuestionDen;
            }
            return 1.0;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                if (hasQuestionCount) obj.put("questionCount", questionCount);
                if (hasTotalMarks) obj.put("totalMarks", totalMarks);
                if (hasMarksPerQuestion) {
                    obj.put("marksPerQuestionNum", marksPerQuestionNum);
                    obj.put("marksPerQuestionDen", marksPerQuestionDen);
                }
                if (hasWrongPenalty) {
                    obj.put("wrongPenaltyNum", wrongPenaltyNum);
                    obj.put("wrongPenaltyDen", wrongPenaltyDen);
                    obj.put("wrongPenaltyText", wrongPenaltyText);
                }
                if (hasExplicitEPenalty) {
                    obj.put("explicitEPenaltyNum", explicitEPenaltyNum);
                    obj.put("explicitEPenaltyDen", explicitEPenaltyDen);
                    obj.put("explicitEPenaltyText", explicitEPenaltyText);
                }
                if (hasBlankPenalty) {
                    obj.put("blankPenaltyNum", blankPenaltyNum);
                    obj.put("blankPenaltyDen", blankPenaltyDen);
                    obj.put("blankPenaltyText", blankPenaltyText);
                }
                if (hasOmrFifthOptionEnabled) {
                    obj.put("omrFifthOptionEnabled", omrFifthOptionEnabled);
                }
                if (hasExtraMinutesForE) {
                    obj.put("extraMinutesForE", extraMinutesForE);
                }
                if (hasDisqualifyBlankPct) {
                    obj.put("disqualifyBlankPct", disqualifyBlankPct);
                }
            } catch (Throwable ignored) {
            }
            return obj;
        }
    }

    public static final class StartAttemptResult {
        public final boolean alreadySubmitted;
        public final String completedAttemptId;
        public final String clientAttemptId;
        public static final int MIN_EXAM_QUESTIONS = 1;
        public static final int MAX_EXAM_QUESTIONS = 500;

        public final long startedAtMs;
        public final int timeLimitSeconds;
        public final int remainingSeconds;
        public final boolean hasRemainingSeconds;
        public final List<TestQuestion> questions;
        public final boolean omrFifthOptionEnabled;
        public final int extraMinutesForE;
        public final double marksPerQuestion;
        public final String wrongPenaltyText;
        public final String blankPenaltyText;
        public final String explicitEPenaltyText;
        public final double disqualifyBlankPct;
        public final int baseTimeLimitMinutes;
        public final int effectiveTimeLimitMinutes;
        public final int effectiveTimeLimitSeconds;
        public final boolean hasEffectiveTimeLimit;
        @Nullable public final EffectiveMarkingRules markingRules;
        public final boolean hasOmrFifthOptionFlag;
        public final boolean hasWrongPenaltyFlag;
        public final boolean hasBlankPenaltyFlag;
        public final boolean hasExplicitEPenaltyFlag;
        public final boolean hasDisqualifyBlankPctFlag;
        public final boolean hasMarksPerQuestionFlag;
        public final boolean hasMalformedMarkingRules;
        public final String markingRulesError;

        public StartAttemptResult(
                boolean alreadySubmitted,
                String completedAttemptId,
                String clientAttemptId,
                long startedAtMs,
                int timeLimitSeconds,
                int remainingSeconds,
                List<TestQuestion> questions) {
            this(alreadySubmitted, completedAttemptId, clientAttemptId, startedAtMs,
                    timeLimitSeconds, remainingSeconds, true, questions,
                    false, 0, 1.0, "0", "0", 10.0, null, 0, 0, 0, false);
        }

        public StartAttemptResult(
                boolean alreadySubmitted,
                String completedAttemptId,
                String clientAttemptId,
                long startedAtMs,
                int timeLimitSeconds,
                int remainingSeconds,
                List<TestQuestion> questions,
                boolean omrFifthOptionEnabled,
                int extraMinutesForE,
                double marksPerQuestion,
                String wrongPenaltyText,
                String blankPenaltyText,
                double disqualifyBlankPct) {
            this(alreadySubmitted, completedAttemptId, clientAttemptId, startedAtMs,
                    timeLimitSeconds, remainingSeconds, true, questions,
                    omrFifthOptionEnabled, extraMinutesForE, marksPerQuestion,
                    wrongPenaltyText, blankPenaltyText, disqualifyBlankPct, null, 0, 0, 0, false);
        }

        public StartAttemptResult(
                boolean alreadySubmitted,
                String completedAttemptId,
                String clientAttemptId,
                long startedAtMs,
                int timeLimitSeconds,
                int remainingSeconds,
                boolean hasRemainingSeconds,
                List<TestQuestion> questions,
                boolean omrFifthOptionEnabled,
                int extraMinutesForE,
                double marksPerQuestion,
                String wrongPenaltyText,
                String blankPenaltyText,
                double disqualifyBlankPct) {
            this(alreadySubmitted, completedAttemptId, clientAttemptId, startedAtMs,
                    timeLimitSeconds, remainingSeconds, hasRemainingSeconds, questions,
                    omrFifthOptionEnabled, extraMinutesForE, marksPerQuestion,
                    wrongPenaltyText, blankPenaltyText, disqualifyBlankPct, null, 0, 0, 0, false);
        }

        public StartAttemptResult(
                boolean alreadySubmitted,
                String completedAttemptId,
                String clientAttemptId,
                long startedAtMs,
                int timeLimitSeconds,
                int remainingSeconds,
                boolean hasRemainingSeconds,
                List<TestQuestion> questions,
                boolean omrFifthOptionEnabled,
                int extraMinutesForE,
                double marksPerQuestion,
                String wrongPenaltyText,
                String blankPenaltyText,
                double disqualifyBlankPct,
                @Nullable EffectiveMarkingRules markingRules,
                int baseTimeLimitMinutes,
                int effectiveTimeLimitMinutes,
                int effectiveTimeLimitSeconds,
                boolean hasEffectiveTimeLimit) {
            this.alreadySubmitted = alreadySubmitted;
            this.completedAttemptId = completedAttemptId != null ? completedAttemptId : "";
            this.clientAttemptId = clientAttemptId != null ? clientAttemptId : "";
            this.startedAtMs = startedAtMs;
            this.timeLimitSeconds = Math.max(0, timeLimitSeconds);
            this.remainingSeconds = Math.max(0, remainingSeconds);
            this.hasRemainingSeconds = hasRemainingSeconds;
            this.questions = questions != null ? Collections.unmodifiableList(questions) : Collections.emptyList();
            this.markingRules = markingRules;
            this.hasOmrFifthOptionFlag = markingRules != null && markingRules.hasOmrFifthOptionEnabled;
            this.hasWrongPenaltyFlag = markingRules != null && markingRules.hasWrongPenalty;
            this.hasBlankPenaltyFlag = markingRules != null && markingRules.hasBlankPenalty;
            this.hasExplicitEPenaltyFlag = markingRules != null && markingRules.hasExplicitEPenalty;
            this.hasDisqualifyBlankPctFlag = markingRules != null && markingRules.hasDisqualifyBlankPct;
            this.hasMarksPerQuestionFlag = markingRules != null && markingRules.hasMarksPerQuestion;
            this.hasMalformedMarkingRules = markingRules != null && markingRules.malformed;
            this.markingRulesError = markingRules != null ? markingRules.validationError : "";
            this.omrFifthOptionEnabled = this.hasOmrFifthOptionFlag ? markingRules.omrFifthOptionEnabled : omrFifthOptionEnabled;
            this.extraMinutesForE = this.omrFifthOptionEnabled ? Math.max(0, extraMinutesForE) : 0;
            this.marksPerQuestion = this.hasMarksPerQuestionFlag
                    ? markingRules.getMarksPerQuestion()
                    : (marksPerQuestion > 0.0 ? marksPerQuestion : 1.0);
            this.wrongPenaltyText = this.hasWrongPenaltyFlag
                    ? markingRules.wrongPenaltyText
                    : (wrongPenaltyText != null && !wrongPenaltyText.trim().isEmpty() ? wrongPenaltyText.trim() : "0");
            this.blankPenaltyText = this.hasBlankPenaltyFlag
                    ? markingRules.blankPenaltyText
                    : (blankPenaltyText != null && !blankPenaltyText.trim().isEmpty() ? blankPenaltyText.trim() : "0");
            this.explicitEPenaltyText = this.hasExplicitEPenaltyFlag ? markingRules.explicitEPenaltyText : "0";
            this.disqualifyBlankPct = this.hasDisqualifyBlankPctFlag
                    ? markingRules.disqualifyBlankPct
                    : ((disqualifyBlankPct >= 1.0 && disqualifyBlankPct <= 100.0) ? disqualifyBlankPct : 10.0);
            this.baseTimeLimitMinutes = Math.max(0, baseTimeLimitMinutes);
            this.effectiveTimeLimitMinutes = Math.max(0, effectiveTimeLimitMinutes);
            this.effectiveTimeLimitSeconds = Math.max(0, effectiveTimeLimitSeconds);
            this.hasEffectiveTimeLimit = hasEffectiveTimeLimit;
        }

        public StartAttemptResult withQuestions(List<TestQuestion> newQuestions) {
            return new StartAttemptResult(
                    alreadySubmitted, completedAttemptId, clientAttemptId, startedAtMs,
                    timeLimitSeconds, remainingSeconds, hasRemainingSeconds, newQuestions,
                    omrFifthOptionEnabled, extraMinutesForE, marksPerQuestion,
                    wrongPenaltyText, blankPenaltyText, disqualifyBlankPct,
                    markingRules, baseTimeLimitMinutes, effectiveTimeLimitMinutes,
                    effectiveTimeLimitSeconds, hasEffectiveTimeLimit);
        }

        public StartAttemptResult withClientAttemptId(String newClientAttemptId) {
            return new StartAttemptResult(
                    alreadySubmitted, completedAttemptId, newClientAttemptId, startedAtMs,
                    timeLimitSeconds, remainingSeconds, hasRemainingSeconds, questions,
                    omrFifthOptionEnabled, extraMinutesForE, marksPerQuestion,
                    wrongPenaltyText, blankPenaltyText, disqualifyBlankPct,
                    markingRules, baseTimeLimitMinutes, effectiveTimeLimitMinutes,
                    effectiveTimeLimitSeconds, hasEffectiveTimeLimit);
        }
    }

    public static final int MIN_EXAM_QUESTIONS = 1;
    public static final int MAX_EXAM_QUESTIONS = 500;

    public enum PendingSubmitState {
        IN_PROGRESS,
        FINALIZED_PENDING,
        SUBMITTING,
        RETRYABLE_FAILURE,
        AUTH_REQUIRED,
        NON_RETRYABLE_REJECTED,
        COMPLETED;

        @NonNull
        public static PendingSubmitState fromWire(@Nullable String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return FINALIZED_PENDING;
            }
            try {
                return PendingSubmitState.valueOf(raw.trim().toUpperCase(Locale.US));
            } catch (IllegalArgumentException ignored) {
                return FINALIZED_PENDING;
            }
        }
    }

    public static final class PendingSubmitRecord {
        public static final int ENVELOPE_VERSION = 2;

        @NonNull public final String ownerUid;
        @NonNull public final String attemptKey;
        @NonNull public final String clientAttemptId;
        @NonNull public final PendingSubmitState state;
        public final int retryCount;
        public final long nextRetryAtMs;
        public final int lastHttpStatus;
        @NonNull public final String lastError;
        public final long createdAtMs;
        public final long updatedAtMs;
        @NonNull public final String payloadJson;

        public PendingSubmitRecord(
                @NonNull String ownerUid,
                @NonNull String attemptKey,
                @NonNull String clientAttemptId,
                @NonNull PendingSubmitState state,
                int retryCount,
                long nextRetryAtMs,
                int lastHttpStatus,
                @Nullable String lastError,
                long createdAtMs,
                long updatedAtMs,
                @NonNull String payloadJson) {
            this.ownerUid = ownerUid.trim();
            this.attemptKey = attemptKey.trim();
            this.clientAttemptId = clientAttemptId.trim();
            this.state = state;
            this.retryCount = Math.max(0, retryCount);
            this.nextRetryAtMs = Math.max(0L, nextRetryAtMs);
            this.lastHttpStatus = Math.max(0, lastHttpStatus);
            this.lastError = lastError != null ? lastError.trim() : "";
            this.createdAtMs = Math.max(0L, createdAtMs);
            this.updatedAtMs = Math.max(0L, updatedAtMs);
            this.payloadJson = payloadJson;
        }

        @NonNull
        public PendingSubmitRecord withState(
                @NonNull PendingSubmitState nextState,
                int nextRetryCount,
                long nextRetryAt,
                int httpStatus,
                @Nullable String error,
                long nowMs) {
            return new PendingSubmitRecord(
                    ownerUid,
                    attemptKey,
                    clientAttemptId,
                    nextState,
                    nextRetryCount,
                    nextRetryAt,
                    httpStatus,
                    error,
                    createdAtMs,
                    nowMs,
                    payloadJson);
        }

        @NonNull
        public org.json.JSONObject toEnvelopeJson() throws org.json.JSONException {
            org.json.JSONObject obj = new org.json.JSONObject();
            obj.put("envelopeVersion", ENVELOPE_VERSION);
            obj.put("ownerUid", ownerUid);
            obj.put("attemptKey", attemptKey);
            obj.put("clientAttemptId", clientAttemptId);
            obj.put("state", state.name());
            obj.put("retryCount", retryCount);
            obj.put("nextRetryAtMs", nextRetryAtMs);
            obj.put("lastHttpStatus", lastHttpStatus);
            obj.put("lastError", lastError);
            obj.put("createdAtMs", createdAtMs);
            obj.put("updatedAtMs", updatedAtMs);
            obj.put("payload", new org.json.JSONObject(payloadJson));
            return obj;
        }

        @Nullable
        public static PendingSubmitRecord fromEnvelopeJson(
                @NonNull String fallbackAttemptKey,
                @Nullable String rawJson) {
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return null;
            }
            try {
                org.json.JSONObject obj = new org.json.JSONObject(rawJson);
                if (obj.optInt("envelopeVersion", 0) == ENVELOPE_VERSION && obj.has("payload")) {
                    org.json.JSONObject payload = obj.optJSONObject("payload");
                    if (payload == null) return null;
                    String owner = obj.optString("ownerUid", "").trim();
                    String key = obj.optString("attemptKey", fallbackAttemptKey).trim();
                    String cid = obj.optString("clientAttemptId", payload.optString("clientAttemptId", "")).trim();
                    if (owner.isEmpty() || key.isEmpty()) return null;
                    return new PendingSubmitRecord(
                            owner,
                            key,
                            cid,
                            PendingSubmitState.fromWire(obj.optString("state", "")),
                            obj.optInt("retryCount", 0),
                            obj.optLong("nextRetryAtMs", 0L),
                            obj.optInt("lastHttpStatus", 0),
                            obj.optString("lastError", ""),
                            obj.optLong("createdAtMs", 0L),
                            obj.optLong("updatedAtMs", 0L),
                            payload.toString());
                }
                // Legacy unbound raw payload: only recoverable if it explicitly carries expectedUid.
                String expectedUid = obj.optString("expectedUid", "").trim();
                String key = obj.optString("examId", fallbackAttemptKey).trim();
                String cid = obj.optString("clientAttemptId", obj.optString("sessionInstanceId", "")).trim();
                if (expectedUid.isEmpty() || key.isEmpty()) {
                    return null;
                }
                return new PendingSubmitRecord(
                        expectedUid,
                        key,
                        cid,
                        PendingSubmitState.FINALIZED_PENDING,
                        0,
                        0L,
                        0,
                        "",
                        0L,
                        0L,
                        obj.toString());
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static final class AttemptAnswerReview {
        public final String questionId;
        public final int number;
        public final String questionText;
        public final String questionTextHi;
        public final String selected;
        public final String selectedText;
        public final String selectedTextHi;
        public final String correct;
        public final String correctText;
        public final String correctTextHi;
        public final String explanation;
        public final String explanationHi;
        public final String topic;
        public boolean isBookmarked;
        public final int timeTakenSeconds;
        public final String imageUrl;
        public final String explanationImageUrl;

        public AttemptAnswerReview(
                String questionId,
                int number,
                String questionText,
                String questionTextHi,
                String selected,
                String selectedText,
                String selectedTextHi,
                String correct,
                String correctText,
                String correctTextHi,
                String explanation,
                String explanationHi,
                String topic,
                boolean isBookmarked,
                int timeTakenSeconds) {
            this(questionId, number, questionText, questionTextHi,
                    selected, selectedText, selectedTextHi,
                    correct, correctText, correctTextHi,
                    explanation, explanationHi, topic,
                    isBookmarked, timeTakenSeconds, "", "");
        }

        public AttemptAnswerReview(
                String questionId,
                int number,
                String questionText,
                String questionTextHi,
                String selected,
                String selectedText,
                String selectedTextHi,
                String correct,
                String correctText,
                String correctTextHi,
                String explanation,
                String explanationHi,
                String topic,
                boolean isBookmarked,
                int timeTakenSeconds,
                String imageUrl,
                String explanationImageUrl) {
            this.questionId = questionId != null ? questionId : "";
            this.number = number;
            this.questionText = questionText != null ? questionText : "";
            this.questionTextHi = questionTextHi != null ? questionTextHi : "";
            this.selected = selected != null ? selected : "";
            this.selectedText = selectedText != null ? selectedText : "";
            this.selectedTextHi = selectedTextHi != null ? selectedTextHi : "";
            this.correct = correct != null ? correct : "";
            this.correctText = correctText != null ? correctText : "";
            this.correctTextHi = correctTextHi != null ? correctTextHi : "";
            this.explanation = explanation != null ? explanation : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.topic = topic != null ? topic : "";
            this.isBookmarked = isBookmarked;
            this.timeTakenSeconds = Math.max(0, timeTakenSeconds);
            this.imageUrl = imageUrl != null ? imageUrl.trim() : "";
            this.explanationImageUrl = explanationImageUrl != null ? explanationImageUrl.trim() : "";
        }

        public boolean isUnattempted() {
            return selected.trim().isEmpty();
        }

        public boolean isExplicitE() {
            return "E".equalsIgnoreCase(selected.trim());
        }

        public boolean isCorrect() {
            return !isUnattempted() && selected.equalsIgnoreCase(correct);
        }

        public String getLocalizedQuestion(boolean hi) {
            return (hi && !questionTextHi.trim().isEmpty()) ? questionTextHi : questionText;
        }

        public String getLocalizedSelectedText(boolean hi) {
            return (hi && !selectedTextHi.trim().isEmpty()) ? selectedTextHi : selectedText;
        }

        public String getLocalizedCorrectText(boolean hi) {
            return (hi && !correctTextHi.trim().isEmpty()) ? correctTextHi : correctText;
        }

        public String getLocalizedExplanation(boolean hi) {
            return (hi && !explanationHi.trim().isEmpty()) ? explanationHi : explanation;
        }

        public boolean hasHindiVariant() {
            return !questionTextHi.trim().isEmpty()
                    || !selectedTextHi.trim().isEmpty()
                    || !correctTextHi.trim().isEmpty()
                    || !explanationHi.trim().isEmpty();
        }
    }

    public static final class AttemptResult {
        public final String attemptId;
        public final String examId;
        public final String examName;
        public final String category;
        public final String displayName;
        public final double score;
        public final int total;
        public final int correct;
        public final int wrong;
        public final int unattempted;
        public final long timestampMs;
        public final int timeTakenSeconds;
        public final int counted;
        public final List<AttemptAnswerReview> answers;
        public final double maxScore;
        public final double positiveTotal;
        public final double wrongPenaltyTotal;
        public final double blankPenaltyTotal;
        public final double explicitEPenaltyTotal;
        public final boolean hasPositiveTotal;
        public final boolean hasWrongPenaltyTotal;
        public final boolean hasBlankPenaltyTotal;
        public final boolean hasExplicitEPenaltyTotal;
        public final boolean hasExplicitECount;
        public final boolean hasUnmarkedCount;
        public final boolean hasAuthoritativeSnapshot;
        public final int unmarkedCount;
        public final int explicitECount;
        public final boolean disqualifiedBlankRule;
        public final boolean omrFifthOptionEnabled;
        public final double disqualifyBlankPct;
        public final double marksPerQuestion;
        public final String wrongPenaltyText;
        public final String blankPenaltyText;
        public final String explicitEPenaltyText;
        @Nullable public final EffectiveMarkingRules markingRules;
        public final boolean leaderboardEnabled;
        @Nullable public final Double percentile;
        public final int peerCount;
        public final boolean percentileReady;

        public AttemptResult(
                String attemptId,
                String examId,
                String examName,
                String category,
                String displayName,
                double score,
                int total,
                int correct,
                int wrong,
                int unattempted,
                long timestampMs,
                int timeTakenSeconds,
                int counted,
                List<AttemptAnswerReview> answers) {
            this(attemptId, examId, examName, category, displayName,
                    score, total, correct, wrong, unattempted, timestampMs, timeTakenSeconds, counted, answers,
                    Math.max(0, total), Math.max(0, correct), 0.0, 0.0,
                    Math.max(0, unattempted), 0, false, false, 10.0, 1.0, "0", "0", true,
                    null, 0, false,
                    0.0, false, false, false, false, false, false, null);
        }

        public AttemptResult(
                String attemptId,
                String examId,
                String examName,
                String category,
                String displayName,
                double score,
                int total,
                int correct,
                int wrong,
                int unattempted,
                long timestampMs,
                int timeTakenSeconds,
                int counted,
                List<AttemptAnswerReview> answers,
                double maxScore,
                double positiveTotal,
                double wrongPenaltyTotal,
                double blankPenaltyTotal,
                int unmarkedCount,
                int explicitECount,
                boolean disqualifiedBlankRule,
                boolean omrFifthOptionEnabled,
                double disqualifyBlankPct,
                double marksPerQuestion,
                String wrongPenaltyText,
                String blankPenaltyText,
                boolean leaderboardEnabled) {
            this(attemptId, examId, examName, category, displayName,
                    score, total, correct, wrong, unattempted, timestampMs, timeTakenSeconds, counted, answers,
                    maxScore, positiveTotal, wrongPenaltyTotal, blankPenaltyTotal,
                    unmarkedCount, explicitECount, disqualifiedBlankRule, omrFifthOptionEnabled,
                    disqualifyBlankPct, marksPerQuestion, wrongPenaltyText, blankPenaltyText, leaderboardEnabled,
                    null, 0, false,
                    0.0, false, false, false, false, false, false, null);
        }

        public AttemptResult(
                String attemptId,
                String examId,
                String examName,
                String category,
                String displayName,
                double score,
                int total,
                int correct,
                int wrong,
                int unattempted,
                long timestampMs,
                int timeTakenSeconds,
                int counted,
                List<AttemptAnswerReview> answers,
                double maxScore,
                double positiveTotal,
                double wrongPenaltyTotal,
                double blankPenaltyTotal,
                int unmarkedCount,
                int explicitECount,
                boolean disqualifiedBlankRule,
                boolean omrFifthOptionEnabled,
                double disqualifyBlankPct,
                double marksPerQuestion,
                String wrongPenaltyText,
                String blankPenaltyText,
                boolean leaderboardEnabled,
                @Nullable Double percentile,
                int peerCount,
                boolean percentileReady) {
            this(attemptId, examId, examName, category, displayName,
                    score, total, correct, wrong, unattempted, timestampMs, timeTakenSeconds, counted, answers,
                    maxScore, positiveTotal, wrongPenaltyTotal, blankPenaltyTotal,
                    unmarkedCount, explicitECount, disqualifiedBlankRule, omrFifthOptionEnabled,
                    disqualifyBlankPct, marksPerQuestion, wrongPenaltyText, blankPenaltyText, leaderboardEnabled,
                    percentile, peerCount, percentileReady,
                    0.0, false, false, false, false, false, false, null);
        }

        public AttemptResult(
                String attemptId,
                String examId,
                String examName,
                String category,
                String displayName,
                double score,
                int total,
                int correct,
                int wrong,
                int unattempted,
                long timestampMs,
                int timeTakenSeconds,
                int counted,
                List<AttemptAnswerReview> answers,
                double maxScore,
                double positiveTotal,
                double wrongPenaltyTotal,
                double blankPenaltyTotal,
                int unmarkedCount,
                int explicitECount,
                boolean disqualifiedBlankRule,
                boolean omrFifthOptionEnabled,
                double disqualifyBlankPct,
                double marksPerQuestion,
                String wrongPenaltyText,
                String blankPenaltyText,
                boolean leaderboardEnabled,
                @Nullable Double percentile,
                int peerCount,
                boolean percentileReady,
                double explicitEPenaltyTotal,
                boolean hasPositiveTotal,
                boolean hasWrongPenaltyTotal,
                boolean hasBlankPenaltyTotal,
                boolean hasExplicitEPenaltyTotal,
                boolean hasExplicitECount,
                boolean hasUnmarkedCount,
                @Nullable EffectiveMarkingRules markingRules) {
            this.attemptId = attemptId != null ? attemptId : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.category = category != null ? category : "";
            this.displayName = displayName != null ? displayName : "";
            this.score = score;
            this.total = Math.max(0, total);
            this.correct = Math.max(0, correct);
            this.wrong = Math.max(0, wrong);
            this.unattempted = Math.max(0, unattempted);
            this.timestampMs = timestampMs;
            this.timeTakenSeconds = Math.max(0, timeTakenSeconds);
            this.counted = counted;
            this.answers = answers != null ? Collections.unmodifiableList(answers) : Collections.emptyList();
            this.markingRules = markingRules;
            this.hasAuthoritativeSnapshot = markingRules != null && markingRules.hasSnapshot;
            this.marksPerQuestion = (markingRules != null && markingRules.hasMarksPerQuestion)
                    ? markingRules.getMarksPerQuestion()
                    : (marksPerQuestion > 0.0 ? marksPerQuestion : 1.0);
            this.maxScore = maxScore > 0.0 ? maxScore : (this.total * this.marksPerQuestion);
            this.positiveTotal = Math.max(0.0, positiveTotal);
            this.wrongPenaltyTotal = Math.max(0.0, wrongPenaltyTotal);
            this.blankPenaltyTotal = Math.max(0.0, blankPenaltyTotal);
            this.explicitEPenaltyTotal = Math.max(0.0, explicitEPenaltyTotal);
            this.hasPositiveTotal = hasPositiveTotal;
            this.hasWrongPenaltyTotal = hasWrongPenaltyTotal;
            this.hasBlankPenaltyTotal = hasBlankPenaltyTotal;
            this.hasExplicitEPenaltyTotal = hasExplicitEPenaltyTotal;
            this.hasExplicitECount = hasExplicitECount;
            this.hasUnmarkedCount = hasUnmarkedCount;
            this.unmarkedCount = Math.max(0, unmarkedCount);
            this.explicitECount = Math.max(0, explicitECount);
            this.disqualifiedBlankRule = disqualifiedBlankRule;
            this.omrFifthOptionEnabled = (markingRules != null && markingRules.hasOmrFifthOptionEnabled)
                    ? markingRules.omrFifthOptionEnabled
                    : omrFifthOptionEnabled;
            this.disqualifyBlankPct = (markingRules != null && markingRules.hasDisqualifyBlankPct)
                    ? markingRules.disqualifyBlankPct
                    : ((disqualifyBlankPct >= 1.0 && disqualifyBlankPct <= 100.0) ? disqualifyBlankPct : 10.0);
            this.wrongPenaltyText = (markingRules != null && markingRules.hasWrongPenalty)
                    ? markingRules.wrongPenaltyText
                    : (wrongPenaltyText != null && !wrongPenaltyText.trim().isEmpty() ? wrongPenaltyText.trim() : "0");
            this.blankPenaltyText = (markingRules != null && markingRules.hasBlankPenalty)
                    ? markingRules.blankPenaltyText
                    : (blankPenaltyText != null && !blankPenaltyText.trim().isEmpty() ? blankPenaltyText.trim() : "0");
            this.explicitEPenaltyText = (markingRules != null && markingRules.hasExplicitEPenalty)
                    ? markingRules.explicitEPenaltyText
                    : "0";
            this.leaderboardEnabled = leaderboardEnabled;
            this.peerCount = Math.max(0, peerCount);
            this.percentileReady = percentileReady && percentile != null && this.peerCount >= 10;
            this.percentile = this.percentileReady ? percentile : null;
        }

        public double getScoreDenominator() {
            return maxScore > 0.0 ? maxScore : Math.max(1, total);
        }

        public int getAccuracyPercent() {
            int attempted = correct + wrong;
            if (attempted <= 0) {
                return 0;
            }
            return (int) Math.round((correct * 100.0) / attempted);
        }
    }

    public static final class LeaderboardEntry {
        public final String userId;
        public final String publicId;
        public final String examId;
        public final String examName;
        public final String displayName;
        public final double score;
        public final int total;
        public final int accuracy;
        public final long timestampMs;
        public final int timeTakenSeconds;
        @Nullable
        public final Integer rankDelta;
        @NonNull
        public final String photoUrl;

        public LeaderboardEntry(
                String userId,
                String examId,
                String examName,
                String displayName,
                double score,
                int total,
                int accuracy,
                long timestampMs,
                int timeTakenSeconds) {
            this(userId, userId, examId, examName, displayName, score, total, accuracy, timestampMs, timeTakenSeconds, null, "");
        }

        public LeaderboardEntry(
                String userId,
                String publicId,
                String examId,
                String examName,
                String displayName,
                double score,
                int total,
                int accuracy,
                long timestampMs,
                int timeTakenSeconds,
                @Nullable Integer rankDelta) {
            this(userId, publicId, examId, examName, displayName, score, total, accuracy, timestampMs, timeTakenSeconds, rankDelta, "");
        }

        public LeaderboardEntry(
                String userId,
                String publicId,
                String examId,
                String examName,
                String displayName,
                double score,
                int total,
                int accuracy,
                long timestampMs,
                int timeTakenSeconds,
                @Nullable Integer rankDelta,
                @Nullable String photoUrl) {
            String rawUid = userId != null ? userId : "";
            String rawPub = publicId != null && !publicId.trim().isEmpty() ? publicId.trim() : rawUid;
            this.userId = rawUid;
            this.publicId = rawPub;
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.displayName = displayName != null && !displayName.trim().isEmpty() ? displayName : "Student";
            this.score = score;
            this.total = Math.max(0, total);
            this.accuracy = Math.max(0, accuracy);
            this.timestampMs = timestampMs;
            this.timeTakenSeconds = Math.max(0, timeTakenSeconds);
            this.rankDelta = rankDelta;
            this.photoUrl = photoUrl != null ? photoUrl.trim() : "";
        }
    }

    public static final class LeaderboardStats {
        public final int participants;
        public final double topperScore;
        public final double averageScore;
        public final Integer myRank;
        public final Double myScore;
        public final Integer myTimeSeconds;
        public final Double myPercentile;
        @Nullable
        public final Integer myRankDelta;
        @Nullable
        public final Double nextRankScoreGap;
        @Nullable
        public final Integer nextRankTargetRank;
        @Nullable
        public final Double nextRankScore;
        public final String selfPublicId;
        public final Map<String, Double> dynamicCutoffs;
        public final String cutoffSource;
        public final boolean calibrating;
        public final String cutoffMode;
        public final boolean estimated;
        public final int officialCutoffYear;
        public final Map<String, Double> officialCutoffs;
        public final int autoCutoffMinSample;
        public final Map<String, Integer> cutoffSampleCount;
        public final Map<String, String> cutoffStatusByCategory;

        public LeaderboardStats(
                int participants,
                double topperScore,
                double averageScore,
                Integer myRank,
                Double myScore,
                Integer myTimeSeconds,
                Double myPercentile) {
            this(participants, topperScore, averageScore, myRank, myScore, myTimeSeconds, myPercentile,
                    Collections.emptyMap(), "auto", false, null, null, null, null, "");
        }

        public LeaderboardStats(
                int participants,
                double topperScore,
                double averageScore,
                Integer myRank,
                Double myScore,
                Integer myTimeSeconds,
                Double myPercentile,
                Map<String, Double> dynamicCutoffs,
                String cutoffSource) {
            this(participants, topperScore, averageScore, myRank, myScore, myTimeSeconds, myPercentile,
                    dynamicCutoffs, cutoffSource, false, null, null, null, null, "");
        }

        public LeaderboardStats(
                int participants,
                double topperScore,
                double averageScore,
                Integer myRank,
                Double myScore,
                Integer myTimeSeconds,
                Double myPercentile,
                Map<String, Double> dynamicCutoffs,
                String cutoffSource,
                boolean calibrating) {
            this(participants, topperScore, averageScore, myRank, myScore, myTimeSeconds, myPercentile,
                    dynamicCutoffs, cutoffSource, calibrating, null, null, null, null, "");
        }

        public LeaderboardStats(
                int participants,
                double topperScore,
                double averageScore,
                Integer myRank,
                Double myScore,
                Integer myTimeSeconds,
                Double myPercentile,
                Map<String, Double> dynamicCutoffs,
                String cutoffSource,
                boolean calibrating,
                @Nullable Integer myRankDelta,
                @Nullable Double nextRankScoreGap,
                @Nullable Integer nextRankTargetRank,
                @Nullable Double nextRankScore,
                String selfPublicId) {
            this(participants, topperScore, averageScore, myRank, myScore, myTimeSeconds, myPercentile,
                    dynamicCutoffs, cutoffSource, calibrating, myRankDelta, nextRankScoreGap,
                    nextRankTargetRank, nextRankScore, selfPublicId,
                    cutoffSource, "smart_auto".equalsIgnoreCase(cutoffSource) || "auto".equalsIgnoreCase(cutoffSource),
                    0, Collections.emptyMap(), 30, Collections.emptyMap(), Collections.emptyMap());
        }

        public LeaderboardStats(
                int participants,
                double topperScore,
                double averageScore,
                Integer myRank,
                Double myScore,
                Integer myTimeSeconds,
                Double myPercentile,
                Map<String, Double> dynamicCutoffs,
                String cutoffSource,
                boolean calibrating,
                @Nullable Integer myRankDelta,
                @Nullable Double nextRankScoreGap,
                @Nullable Integer nextRankTargetRank,
                @Nullable Double nextRankScore,
                String selfPublicId,
                String cutoffMode,
                boolean estimated,
                int officialCutoffYear,
                Map<String, Double> officialCutoffs,
                int autoCutoffMinSample,
                Map<String, Integer> cutoffSampleCount,
                Map<String, String> cutoffStatusByCategory) {
            this.participants = Math.max(0, participants);
            this.topperScore = topperScore;
            this.averageScore = averageScore;
            this.myRank = myRank;
            this.myScore = myScore;
            this.myTimeSeconds = myTimeSeconds;
            this.myPercentile = myPercentile;
            this.myRankDelta = myRankDelta;
            this.nextRankScoreGap = nextRankScoreGap;
            this.nextRankTargetRank = nextRankTargetRank;
            this.nextRankScore = nextRankScore;
            this.selfPublicId = selfPublicId != null ? selfPublicId.trim() : "";
            this.dynamicCutoffs = dynamicCutoffs != null && !dynamicCutoffs.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(dynamicCutoffs))
                    : Collections.emptyMap();
            this.cutoffSource = cutoffSource != null && !cutoffSource.trim().isEmpty() ? cutoffSource.trim() : "auto";
            this.calibrating = calibrating;
            this.cutoffMode = cutoffMode != null && !cutoffMode.trim().isEmpty() ? cutoffMode.trim() : this.cutoffSource;
            this.estimated = estimated;
            this.officialCutoffYear = Math.max(0, officialCutoffYear);
            this.officialCutoffs = officialCutoffs != null && !officialCutoffs.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(officialCutoffs))
                    : Collections.emptyMap();
            this.autoCutoffMinSample = Math.max(5, autoCutoffMinSample > 0 ? autoCutoffMinSample : 30);
            this.cutoffSampleCount = cutoffSampleCount != null && !cutoffSampleCount.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(cutoffSampleCount))
                    : Collections.emptyMap();
            this.cutoffStatusByCategory = cutoffStatusByCategory != null && !cutoffStatusByCategory.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(cutoffStatusByCategory))
                    : Collections.emptyMap();
        }

        public Double getCutoffForCategory(String studentCategory) {
            return ExamSummary.lookupCategoryScore(dynamicCutoffs, studentCategory);
        }

        public Double getOfficialCutoffForCategory(String studentCategory) {
            return ExamSummary.lookupCategoryScore(officialCutoffs, studentCategory);
        }

        public int getCategorySampleCount(String studentCategory) {
            if (cutoffSampleCount.isEmpty()) {
                return -1;
            }
            String normalized = studentCategory != null ? studentCategory.trim() : "";
            for (Map.Entry<String, Integer> entry : cutoffSampleCount.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(normalized)) {
                    return entry.getValue() != null ? entry.getValue() : 0;
                }
            }
            if ("OBC (NCL)".equalsIgnoreCase(normalized) && cutoffSampleCount.containsKey("OBC")) {
                Integer v = cutoffSampleCount.get("OBC");
                return v != null ? v : 0;
            }
            if ("OBC".equalsIgnoreCase(normalized) && cutoffSampleCount.containsKey("OBC (NCL)")) {
                Integer v = cutoffSampleCount.get("OBC (NCL)");
                return v != null ? v : 0;
            }
            return -1;
        }

        public boolean isCategoryInsufficientData(String studentCategory) {
            String normalized = studentCategory != null ? studentCategory.trim() : "";
            for (Map.Entry<String, String> entry : cutoffStatusByCategory.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(normalized) && "insufficient_data".equalsIgnoreCase(entry.getValue())) {
                    return true;
                }
            }
            if ("OBC (NCL)".equalsIgnoreCase(normalized) && "insufficient_data".equalsIgnoreCase(cutoffStatusByCategory.get("OBC"))) {
                return true;
            }
            int sample = getCategorySampleCount(studentCategory);
            if ((estimated || "auto".equalsIgnoreCase(cutoffMode) || "smart_auto".equalsIgnoreCase(cutoffSource))
                    && sample >= 0 && sample < autoCutoffMinSample) {
                return true;
            }
            return "insufficient_data".equalsIgnoreCase(cutoffSource)
                    && getCutoffForCategory(studentCategory) == null;
        }
    }

    public static final class LeaderboardTheme {
        public static final LeaderboardTheme EMPTY = new LeaderboardTheme("", "", "", "");
        public final String heroIcon;
        public final String rank1Icon;
        public final String rank2Icon;
        public final String rank3Icon;

        public LeaderboardTheme(String heroIcon, String rank1Icon, String rank2Icon, String rank3Icon) {
            this.heroIcon = heroIcon != null ? heroIcon.trim() : "";
            this.rank1Icon = rank1Icon != null ? rank1Icon.trim() : "";
            this.rank2Icon = rank2Icon != null ? rank2Icon.trim() : "";
            this.rank3Icon = rank3Icon != null ? rank3Icon.trim() : "";
        }

        public boolean hasCustomIcons() {
            return !heroIcon.isEmpty() || !rank1Icon.isEmpty() || !rank2Icon.isEmpty() || !rank3Icon.isEmpty();
        }

        public LeaderboardTheme resolveOver(LeaderboardTheme globalDefault) {
            LeaderboardTheme fallback = globalDefault != null ? globalDefault : EMPTY;
            if (!hasCustomIcons()) {
                return fallback;
            }
            return new LeaderboardTheme(
                    !heroIcon.isEmpty() ? heroIcon : fallback.heroIcon,
                    !rank1Icon.isEmpty() ? rank1Icon : fallback.rank1Icon,
                    !rank2Icon.isEmpty() ? rank2Icon : fallback.rank2Icon,
                    !rank3Icon.isEmpty() ? rank3Icon : fallback.rank3Icon
            );
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("heroIcon", heroIcon);
                obj.put("rank1Icon", rank1Icon);
                obj.put("rank2Icon", rank2Icon);
                obj.put("rank3Icon", rank3Icon);
            } catch (Exception ignored) {
            }
            return obj;
        }

        public static LeaderboardTheme fromJson(JSONObject obj) {
            if (obj == null) {
                return EMPTY;
            }
            return new LeaderboardTheme(
                    cleanField(obj, "heroIcon", cleanField(obj, "hero_icon", "")),
                    cleanField(obj, "rank1Icon", cleanField(obj, "rank1_icon", "")),
                    cleanField(obj, "rank2Icon", cleanField(obj, "rank2_icon", "")),
                    cleanField(obj, "rank3Icon", cleanField(obj, "rank3_icon", ""))
            );
        }

        private static String cleanField(JSONObject obj, String key, String fallback) {
            if (obj == null || obj.isNull(key)) return fallback;
            String v = obj.optString(key, fallback);
            return (v == null || "null".equalsIgnoreCase(v.trim())) ? fallback : v.trim();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof LeaderboardTheme)) return false;
            LeaderboardTheme other = (LeaderboardTheme) o;
            return heroIcon.equals(other.heroIcon)
                    && rank1Icon.equals(other.rank1Icon)
                    && rank2Icon.equals(other.rank2Icon)
                    && rank3Icon.equals(other.rank3Icon);
        }

        @Override
        public int hashCode() {
            int result = heroIcon.hashCode();
            result = 31 * result + rank1Icon.hashCode();
            result = 31 * result + rank2Icon.hashCode();
            result = 31 * result + rank3Icon.hashCode();
            return result;
        }
    }

    public static final class LeaderboardBundle {
        public final List<LeaderboardEntry> entries;
        public final LeaderboardStats stats;
        public final LeaderboardTheme theme;
        public final String period;
        public final boolean showRankDelta;
        public final String selfPublicId;

        public LeaderboardBundle(List<LeaderboardEntry> entries, LeaderboardStats stats) {
            this(entries, stats, LeaderboardTheme.EMPTY, "all_time", true, "");
        }

        public LeaderboardBundle(List<LeaderboardEntry> entries, LeaderboardStats stats, LeaderboardTheme theme) {
            this(entries, stats, theme, "all_time", true, "");
        }

        public LeaderboardBundle(
                List<LeaderboardEntry> entries,
                LeaderboardStats stats,
                LeaderboardTheme theme,
                String period,
                boolean showRankDelta,
                String selfPublicId) {
            this.entries = entries != null ? Collections.unmodifiableList(entries) : Collections.emptyList();
            this.stats = stats;
            this.theme = theme != null ? theme : LeaderboardTheme.EMPTY;
            this.period = (period != null && !period.trim().isEmpty()) ? period.trim() : "all_time";
            this.showRankDelta = showRankDelta;
            String selfFromStats = stats != null ? stats.selfPublicId : "";
            this.selfPublicId = (selfPublicId != null && !selfPublicId.trim().isEmpty()) ? selfPublicId.trim() : selfFromStats;
        }
    }

    public static final class BroadcastItem {
        public final String id;
        public final String title;
        public final String message;
        public final String type;
        public final long sentAtMs;
        public final String stickerDocId;
        public final String stickerAccessHash;
        public final int stickerDcId;
        public final String stickerEmoji;
        public final String imageUrl;
        public final String stickerSetId;
        public final String stickerSetAccessHash;
        public final String stickerMimeType;
        public final boolean isPinned;
        public final Map<String, Integer> reactions;
        public final String myReaction;

        public BroadcastItem(String id, String title, String message, String type, long sentAtMs) {
            this(id, title, message, type, sentAtMs, "", "", 0, "", "", "", "", "", false, null, "");
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                String type,
                long sentAtMs,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji) {
            this(id, title, message, type, sentAtMs, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, "", "", "", "", false, null, "");
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                String type,
                long sentAtMs,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji,
                String imageUrl) {
            this(id, title, message, type, sentAtMs, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, imageUrl, "", "", "", false, null, "");
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                String type,
                long sentAtMs,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji,
                String imageUrl,
                String stickerSetId,
                String stickerSetAccessHash,
                String stickerMimeType) {
            this(id, title, message, type, sentAtMs, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, imageUrl, stickerSetId, stickerSetAccessHash, stickerMimeType, false, null, "");
        }

        public BroadcastItem(
                String id,
                String title,
                String message,
                String type,
                long sentAtMs,
                String stickerDocId,
                String stickerAccessHash,
                int stickerDcId,
                String stickerEmoji,
                String imageUrl,
                String stickerSetId,
                String stickerSetAccessHash,
                String stickerMimeType,
                boolean isPinned,
                @Nullable Map<String, Integer> reactions,
                @Nullable String myReaction) {
            this.id = id != null ? id : "";
            this.title = title != null ? title : "";
            this.message = message != null ? message : "";
            this.type = type != null ? type : "announcement";
            this.sentAtMs = sentAtMs;
            this.stickerDocId = stickerDocId != null ? stickerDocId : "";
            this.stickerAccessHash = stickerAccessHash != null ? stickerAccessHash : "";
            this.stickerDcId = Math.max(0, stickerDcId);
            this.stickerEmoji = stickerEmoji != null ? stickerEmoji : "";
            this.imageUrl = imageUrl != null ? imageUrl.trim() : "";
            this.stickerSetId = stickerSetId != null ? stickerSetId.trim() : "";
            this.stickerSetAccessHash = stickerSetAccessHash != null ? stickerSetAccessHash.trim() : "";
            this.stickerMimeType = stickerMimeType != null ? stickerMimeType.trim() : "";
            this.isPinned = isPinned;
            if (reactions != null && !reactions.isEmpty()) {
                this.reactions = Collections.unmodifiableMap(new java.util.LinkedHashMap<>(reactions));
            } else {
                this.reactions = Collections.emptyMap();
            }
            this.myReaction = myReaction != null ? myReaction.trim() : "";
        }

        public BroadcastItem withReactionUpdate(@Nullable Map<String, Integer> nextReactions, @Nullable String nextMyReaction) {
            return new BroadcastItem(id, title, message, type, sentAtMs, stickerDocId, stickerAccessHash,
                    stickerDcId, stickerEmoji, imageUrl, stickerSetId, stickerSetAccessHash, stickerMimeType,
                    isPinned, nextReactions, nextMyReaction);
        }

        public BroadcastItem withPinned(boolean nextPinned) {
            return new BroadcastItem(id, title, message, type, sentAtMs, stickerDocId, stickerAccessHash,
                    stickerDcId, stickerEmoji, imageUrl, stickerSetId, stickerSetAccessHash, stickerMimeType,
                    nextPinned, reactions, myReaction);
        }

        public BroadcastItem withEditedContent(String nextTitle, String nextMessage) {
            return new BroadcastItem(id, nextTitle, nextMessage, type, sentAtMs, stickerDocId, stickerAccessHash,
                    stickerDcId, stickerEmoji, imageUrl, stickerSetId, stickerSetAccessHash, stickerMimeType,
                    isPinned, reactions, myReaction);
        }

        public boolean hasSticker() {
            return !stickerDocId.trim().isEmpty();
        }

        public boolean hasImage() {
            return !imageUrl.isEmpty();
        }
    }

    public static String buildAttemptKey(String examId, String generatedTestId) {
        String base = examId != null ? examId.trim() : "";
        String test = generatedTestId != null ? generatedTestId.trim() : "";
        if (!base.isEmpty() && !test.isEmpty()) {
            return base + "__" + test;
        }
        return !base.isEmpty() ? base : test;
    }

    public static final class StudyTopicStat {
        public final String topic;
        public final int totalCount;
        public final int attemptedCount;
        public final int correctCount;
        public final int wrongCount;
        public final int accuracyPercent;

        public StudyTopicStat(String topic, int totalCount, int attemptedCount, int correctCount, int wrongCount, int accuracyPercent) {
            this.topic = topic != null ? topic.trim() : "";
            this.totalCount = Math.max(0, totalCount);
            this.attemptedCount = Math.max(0, attemptedCount);
            this.correctCount = Math.max(0, correctCount);
            this.wrongCount = Math.max(0, wrongCount);
            this.accuracyPercent = Math.max(0, Math.min(100, accuracyPercent));
        }
    }

    public static final class StudyWrongQuestion {
        public final String questionId;
        public final String questionText;
        public final String questionTextHi;
        public final String optionA;
        public final String optionB;
        public final String optionC;
        public final String optionD;
        public final String optionAHi;
        public final String optionBHi;
        public final String optionCHi;
        public final String optionDHi;
        public final String selected;
        public final String selectedText;
        public final String selectedTextHi;
        public final String correct;
        public final String correctText;
        public final String correctTextHi;
        public final String explanation;
        public final String explanationHi;
        public final String topic;
        public final String examId;
        public final String examName;
        public final long timestamp;
        public final boolean isPyq;
        public final int pyqYear;
        public final String pyqPaper;

        public StudyWrongQuestion(
                String questionId,
                String questionText,
                String questionTextHi,
                String optionA,
                String optionB,
                String optionC,
                String optionD,
                String optionAHi,
                String optionBHi,
                String optionCHi,
                String optionDHi,
                String selected,
                String selectedText,
                String selectedTextHi,
                String correct,
                String correctText,
                String correctTextHi,
                String explanation,
                String explanationHi,
                String topic,
                String examId,
                String examName,
                long timestamp,
                boolean isPyq,
                int pyqYear,
                String pyqPaper) {
            this.questionId = questionId != null ? questionId : "";
            this.questionText = questionText != null ? questionText : "";
            this.questionTextHi = questionTextHi != null ? questionTextHi : "";
            this.optionA = optionA != null ? optionA : "";
            this.optionB = optionB != null ? optionB : "";
            this.optionC = optionC != null ? optionC : "";
            this.optionD = optionD != null ? optionD : "";
            this.optionAHi = optionAHi != null ? optionAHi : "";
            this.optionBHi = optionBHi != null ? optionBHi : "";
            this.optionCHi = optionCHi != null ? optionCHi : "";
            this.optionDHi = optionDHi != null ? optionDHi : "";
            this.selected = selected != null ? selected : "";
            this.selectedText = selectedText != null ? selectedText : "";
            this.selectedTextHi = selectedTextHi != null ? selectedTextHi : "";
            this.correct = correct != null ? correct : "";
            this.correctText = correctText != null ? correctText : "";
            this.correctTextHi = correctTextHi != null ? correctTextHi : "";
            this.explanation = explanation != null ? explanation : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.topic = topic != null ? topic.trim() : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.timestamp = Math.max(0L, timestamp);
            this.isPyq = isPyq;
            this.pyqYear = Math.max(0, pyqYear);
            this.pyqPaper = pyqPaper != null ? pyqPaper : "";
        }

        public boolean hasHindiVariant() {
            return !questionTextHi.trim().isEmpty()
                    || !explanationHi.trim().isEmpty()
                    || !optionAHi.trim().isEmpty()
                    || !optionBHi.trim().isEmpty()
                    || !optionCHi.trim().isEmpty()
                    || !optionDHi.trim().isEmpty()
                    || !selectedTextHi.trim().isEmpty()
                    || !correctTextHi.trim().isEmpty();
        }

        public String getLocalizedQuestion(boolean hi) {
            return (hi && !questionTextHi.trim().isEmpty()) ? questionTextHi : questionText;
        }

        public String getLocalizedSelectedText(boolean hi) {
            return (hi && !selectedTextHi.trim().isEmpty()) ? selectedTextHi : selectedText;
        }

        public String getLocalizedCorrectText(boolean hi) {
            return (hi && !correctTextHi.trim().isEmpty()) ? correctTextHi : correctText;
        }

        public String getLocalizedExplanation(boolean hi) {
            return (hi && !explanationHi.trim().isEmpty()) ? explanationHi : explanation;
        }
    }

    public static final class BookmarkedQuestion {
        public final String questionId;
        public final String examId;
        public final String examName;
        public final int questionNumber;
        public final String questionText;
        public final String questionTextHi;
        public final String optionA;
        public final String optionB;
        public final String optionC;
        public final String optionD;
        public final String optionAHi;
        public final String optionBHi;
        public final String optionCHi;
        public final String optionDHi;
        public final String correctAnswer;
        public final String explanation;
        public final String explanationHi;
        public final String topic;
        public final boolean isPyq;
        public final int pyqYear;
        public final String pyqPaper;
        public final long bookmarkedAt;
        public final String personalNote;
        public final long noteUpdatedAt;

        public BookmarkedQuestion(
                String questionId,
                String examId,
                String examName,
                int questionNumber,
                String questionText,
                String questionTextHi,
                String optionA,
                String optionB,
                String optionC,
                String optionD,
                String optionAHi,
                String optionBHi,
                String optionCHi,
                String optionDHi,
                String correctAnswer,
                String explanation,
                String explanationHi,
                String topic,
                boolean isPyq,
                int pyqYear,
                String pyqPaper,
                long bookmarkedAt,
                String personalNote,
                long noteUpdatedAt) {
            this.questionId = questionId != null ? questionId : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.questionNumber = Math.max(1, questionNumber);
            this.questionText = questionText != null ? questionText : "";
            this.questionTextHi = questionTextHi != null ? questionTextHi : "";
            this.optionA = optionA != null ? optionA : "";
            this.optionB = optionB != null ? optionB : "";
            this.optionC = optionC != null ? optionC : "";
            this.optionD = optionD != null ? optionD : "";
            this.optionAHi = optionAHi != null ? optionAHi : "";
            this.optionBHi = optionBHi != null ? optionBHi : "";
            this.optionCHi = optionCHi != null ? optionCHi : "";
            this.optionDHi = optionDHi != null ? optionDHi : "";
            this.correctAnswer = correctAnswer != null ? correctAnswer : "";
            this.explanation = explanation != null ? explanation : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.topic = topic != null ? topic.trim() : "";
            this.isPyq = isPyq;
            this.pyqYear = Math.max(0, pyqYear);
            this.pyqPaper = pyqPaper != null ? pyqPaper : "";
            this.bookmarkedAt = Math.max(0L, bookmarkedAt);
            this.personalNote = personalNote != null ? personalNote : "";
            this.noteUpdatedAt = Math.max(0L, noteUpdatedAt);
        }

        public boolean hasHindiVariant() {
            return !questionTextHi.trim().isEmpty()
                    || !explanationHi.trim().isEmpty()
                    || !optionAHi.trim().isEmpty()
                    || !optionBHi.trim().isEmpty()
                    || !optionCHi.trim().isEmpty()
                    || !optionDHi.trim().isEmpty();
        }

        public String getLocalizedQuestion(boolean hi) {
            return (hi && !questionTextHi.trim().isEmpty()) ? questionTextHi : questionText;
        }

        public String getLocalizedExplanation(boolean hi) {
            return (hi && !explanationHi.trim().isEmpty()) ? explanationHi : explanation;
        }

        public BookmarkedQuestion withPersonalNote(String nextNote, long nextUpdatedAt) {
            return new BookmarkedQuestion(
                    questionId, examId, examName, questionNumber,
                    questionText, questionTextHi,
                    optionA, optionB, optionC, optionD,
                    optionAHi, optionBHi, optionCHi, optionDHi,
                    correctAnswer, explanation, explanationHi,
                    topic, isPyq, pyqYear, pyqPaper,
                    bookmarkedAt, nextNote, nextUpdatedAt);
        }
    }

    public static final class StudyHubSummary {
        public final int dailyStreak;
        public final int longestStreak;
        public final String lastActiveDate;
        public final String todayDate;
        public final int todayAttemptCount;
        public final int todayQuestionsAnswered;
        public final int dailyQuestionGoal;
        public final long goalUpdatedAt;
        public final int bookmarksCount;
        public final List<StudyTopicStat> weakTopics;
        public final List<StudyWrongQuestion> wrongRevisionQueue;

        public StudyHubSummary(
                int dailyStreak,
                int longestStreak,
                String lastActiveDate,
                String todayDate,
                int todayAttemptCount,
                int todayQuestionsAnswered,
                int dailyQuestionGoal,
                long goalUpdatedAt,
                int bookmarksCount,
                List<StudyTopicStat> weakTopics,
                List<StudyWrongQuestion> wrongRevisionQueue) {
            this.dailyStreak = Math.max(0, dailyStreak);
            this.longestStreak = Math.max(0, longestStreak);
            this.lastActiveDate = lastActiveDate != null ? lastActiveDate : "";
            this.todayDate = todayDate != null ? todayDate : "";
            this.todayAttemptCount = Math.max(0, todayAttemptCount);
            this.todayQuestionsAnswered = Math.max(0, todayQuestionsAnswered);
            this.dailyQuestionGoal = Math.max(5, Math.min(200, dailyQuestionGoal));
            this.goalUpdatedAt = Math.max(0L, goalUpdatedAt);
            this.bookmarksCount = Math.max(0, bookmarksCount);
            this.weakTopics = weakTopics != null ? Collections.unmodifiableList(new ArrayList<>(weakTopics)) : Collections.emptyList();
            this.wrongRevisionQueue = wrongRevisionQueue != null ? Collections.unmodifiableList(new ArrayList<>(wrongRevisionQueue)) : Collections.emptyList();
        }

        public int goalProgressPercent() {
            return Math.min(100, Math.round((todayQuestionsAnswered * 100f) / Math.max(1, dailyQuestionGoal)));
        }

        public StudyHubSummary withDailyGoal(int nextGoal) {
            return new StudyHubSummary(
                    dailyStreak, longestStreak, lastActiveDate, todayDate,
                    todayAttemptCount, todayQuestionsAnswered,
                    nextGoal, System.currentTimeMillis(), bookmarksCount,
                    weakTopics, wrongRevisionQueue);
        }
    }

    public static final class AttemptSessionSummary {
        public final String examId;
        public final String status;
        public final long startedAtMs;
        public final int timeLimitSeconds;
        public final int accumulatedActiveSeconds;
        public final long updatedAtMs;
        public final String clientAttemptId;
        public final boolean fromLocalDraft;

        public AttemptSessionSummary(
                String examId,
                String status,
                long startedAtMs,
                int timeLimitSeconds,
                int accumulatedActiveSeconds,
                long updatedAtMs,
                String clientAttemptId,
                boolean fromLocalDraft) {
            this.examId = examId != null ? examId.trim() : "";
            String normStatus = status != null ? status.trim().toUpperCase(Locale.US) : "RUNNING";
            this.status = "PAUSED".equals(normStatus) ? "PAUSED" : "RUNNING";
            this.startedAtMs = Math.max(0L, startedAtMs);
            this.timeLimitSeconds = Math.max(0, timeLimitSeconds);
            this.accumulatedActiveSeconds = Math.max(0, accumulatedActiveSeconds);
            this.updatedAtMs = Math.max(0L, updatedAtMs);
            this.clientAttemptId = clientAttemptId != null ? clientAttemptId.trim() : "";
            this.fromLocalDraft = fromLocalDraft;
        }

        public boolean isPaused() {
            return "PAUSED".equalsIgnoreCase(status);
        }
    }

    // ---- Pack 9B: Mistake Notebook & Practice Drill Models ----

    public static final class MistakeFacetExam {
        public final String examId;
        public final String examName;
        public final int count;

        public MistakeFacetExam(String examId, String examName, int count) {
            this.examId = examId != null ? examId : "";
            this.examName = examName != null && !examName.trim().isEmpty() ? examName.trim() : "Exam";
            this.count = Math.max(0, count);
        }
    }

    public static final class MistakeFacetTopic {
        public final String topic;
        public final int count;

        public MistakeFacetTopic(String topic, int count) {
            this.topic = topic != null ? topic.trim() : "";
            this.count = Math.max(0, count);
        }
    }

    public static final class MistakeItem {
        public final String questionId;
        public final String examId;
        public final String examName;
        public final String topic;
        public final String questionText;
        public final String questionTextHi;
        public final String selected;
        public final String selectedText;
        public final String selectedTextHi;
        public final String correct;
        public final String correctText;
        public final String correctTextHi;
        public final String explanation;
        public final String explanationHi;
        public final boolean explanationsLocked;
        public final String optionA;
        public final String optionB;
        public final String optionC;
        public final String optionD;
        public final String optionAHi;
        public final String optionBHi;
        public final String optionCHi;
        public final String optionDHi;
        public final int timesMissed;
        public final boolean mastered;
        public final long timestampMs;

        public MistakeItem(
                String questionId,
                String examId,
                String examName,
                String topic,
                String questionText,
                String questionTextHi,
                String selected,
                String selectedText,
                String selectedTextHi,
                String correct,
                String correctText,
                String correctTextHi,
                String explanation,
                String explanationHi,
                boolean explanationsLocked,
                String optionA,
                String optionB,
                String optionC,
                String optionD,
                String optionAHi,
                String optionBHi,
                String optionCHi,
                String optionDHi,
                int timesMissed,
                boolean mastered,
                long timestampMs) {
            this.questionId = questionId != null ? questionId : "";
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "";
            this.topic = topic != null ? topic.trim() : "";
            this.questionText = questionText != null ? questionText : "";
            this.questionTextHi = questionTextHi != null ? questionTextHi : "";
            this.selected = selected != null ? selected : "";
            this.selectedText = selectedText != null ? selectedText : "";
            this.selectedTextHi = selectedTextHi != null ? selectedTextHi : "";
            this.correct = correct != null ? correct : "";
            this.correctText = correctText != null ? correctText : "";
            this.correctTextHi = correctTextHi != null ? correctTextHi : "";
            this.explanation = explanation != null ? explanation : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.explanationsLocked = explanationsLocked;
            this.optionA = optionA != null ? optionA : "";
            this.optionB = optionB != null ? optionB : "";
            this.optionC = optionC != null ? optionC : "";
            this.optionD = optionD != null ? optionD : "";
            this.optionAHi = optionAHi != null ? optionAHi : "";
            this.optionBHi = optionBHi != null ? optionBHi : "";
            this.optionCHi = optionCHi != null ? optionCHi : "";
            this.optionDHi = optionDHi != null ? optionDHi : "";
            this.timesMissed = Math.max(1, timesMissed);
            this.mastered = mastered;
            this.timestampMs = timestampMs;
        }

        public boolean hasHindiVariant() {
            return !questionTextHi.trim().isEmpty() || !optionAHi.trim().isEmpty();
        }

        public boolean hasOptions() {
            return !optionA.trim().isEmpty() || !optionB.trim().isEmpty()
                    || !optionAHi.trim().isEmpty() || !optionBHi.trim().isEmpty();
        }

        public boolean isSkipped() {
            return selected.trim().isEmpty();
        }

        public MistakeDrillItem toDrillItem(int displayNumber) {
            TestQuestion q = new TestQuestion(
                    questionId, examId, displayNumber,
                    questionText, questionTextHi,
                    optionA, optionB, optionC, optionD,
                    optionAHi, optionBHi, optionCHi, optionDHi,
                    topic);
            return new MistakeDrillItem(q, correct, explanation, explanationHi, explanationsLocked);
        }
    }

    public static final class MistakeNotebookData {
        public final List<MistakeItem> items;
        public final int totalMistakes;
        public final int masteredCount;
        public final List<MistakeFacetExam> exams;
        public final List<MistakeFacetTopic> topics;

        public MistakeNotebookData(
                List<MistakeItem> items,
                int totalMistakes,
                int masteredCount,
                List<MistakeFacetExam> exams,
                List<MistakeFacetTopic> topics) {
            this.items = items != null ? Collections.unmodifiableList(new ArrayList<>(items)) : Collections.emptyList();
            this.totalMistakes = Math.max(0, totalMistakes);
            this.masteredCount = Math.max(0, masteredCount);
            this.exams = exams != null ? Collections.unmodifiableList(new ArrayList<>(exams)) : Collections.emptyList();
            this.topics = topics != null ? Collections.unmodifiableList(new ArrayList<>(topics)) : Collections.emptyList();
        }
    }

    public static final class TutorCheckResult {
        public final String questionId;
        public final String selectedAnswer;
        public final String correctAnswer;
        public final boolean isCorrect;
        public final boolean explanationsLocked;
        public final String explanation;
        public final String explanationHi;
        public final String explanationImageUrl;

        public TutorCheckResult(
                String questionId,
                String selectedAnswer,
                String correctAnswer,
                boolean isCorrect,
                boolean explanationsLocked,
                String explanation,
                String explanationHi,
                String explanationImageUrl) {
            this.questionId = questionId != null ? questionId : "";
            this.selectedAnswer = selectedAnswer != null ? selectedAnswer.trim().toUpperCase(Locale.US) : "";
            this.correctAnswer = correctAnswer != null ? correctAnswer.trim().toUpperCase(Locale.US) : "";
            this.isCorrect = isCorrect;
            this.explanationsLocked = explanationsLocked;
            this.explanation = explanation != null ? explanation : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.explanationImageUrl = explanationImageUrl != null ? explanationImageUrl.trim() : "";
        }

        public String getLocalizedExplanation(boolean preferHindi) {
            if (preferHindi && !explanationHi.trim().isEmpty()) {
                return explanationHi;
            }
            return explanation;
        }
    }

    public static final class AnswerChangeSummary {
        public final int rightToWrong;
        public final int wrongToRight;
        public final int wrongToWrong;

        public AnswerChangeSummary(int rightToWrong, int wrongToRight, int wrongToWrong) {
            this.rightToWrong = Math.max(0, rightToWrong);
            this.wrongToRight = Math.max(0, wrongToRight);
            this.wrongToWrong = Math.max(0, wrongToWrong);
        }

        public int totalChanged() {
            return rightToWrong + wrongToRight + wrongToWrong;
        }

        public String formatLine() {
            return "Right \u2192 Wrong: " + rightToWrong
                    + "  \u2022  Wrong \u2192 Right: " + wrongToRight
                    + "  \u2022  Wrong \u2192 Wrong: " + wrongToWrong;
        }

        public static AnswerChangeSummary compute(
                @Nullable List<AttemptAnswerReview> answers,
                @Nullable Map<String, String> firstPicks) {
            if (answers == null || answers.isEmpty() || firstPicks == null || firstPicks.isEmpty()) {
                return new AnswerChangeSummary(0, 0, 0);
            }
            int r2w = 0;
            int w2r = 0;
            int w2w = 0;
            for (AttemptAnswerReview a : answers) {
                if (a == null || a.questionId.isEmpty() || a.isUnattempted() || a.isExplicitE()) continue;
                String first = firstPicks.get(a.questionId);
                if (first == null || first.trim().isEmpty()) continue;
                String f = first.trim().toUpperCase(Locale.US);
                String fin = a.selected.trim().toUpperCase(Locale.US);
                String corr = a.correct.trim().toUpperCase(Locale.US);
                if (f.equals(fin) || corr.isEmpty()) continue;
                boolean firstRight = f.equals(corr);
                boolean finalRight = fin.equals(corr);
                if (firstRight && !finalRight) {
                    r2w++;
                } else if (!firstRight && finalRight) {
                    w2r++;
                } else if (!firstRight && !finalRight) {
                    w2w++;
                }
            }
            return new AnswerChangeSummary(r2w, w2r, w2w);
        }
    }

    public static final class MistakeDrillItem {
        public final TestQuestion question;
        public final String correctAnswer;
        public final String explanation;
        public final String explanationHi;
        public final boolean explanationsLocked;

        public MistakeDrillItem(
                TestQuestion question,
                String correctAnswer,
                String explanation,
                String explanationHi,
                boolean explanationsLocked) {
            this.question = question;
            this.correctAnswer = correctAnswer != null ? correctAnswer.trim().toUpperCase(Locale.US) : "";
            this.explanation = explanation != null ? explanation : "";
            this.explanationHi = explanationHi != null ? explanationHi : "";
            this.explanationsLocked = explanationsLocked;
        }
    }
}
