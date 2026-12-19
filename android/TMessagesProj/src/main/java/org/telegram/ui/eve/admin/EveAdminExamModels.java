package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Domain JSON parsers for Exams, Generated Tests, and Question Bank models.
 */
public final class EveAdminExamModels {

    private EveAdminExamModels() {
    }

    public static Map<String, Double> parseFlexibleCutoffs(JSONObject cObj) {
        Map<String, Double> parsedCutoffs = new LinkedHashMap<>();
        if (cObj == null) {
            return parsedCutoffs;
        }
        java.util.Iterator<String> keys = cObj.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (k == null) continue;
            String cleanKey = k.trim();
            if (cleanKey.isEmpty() || cObj.isNull(k)) continue;
            double v = cObj.optDouble(k, Double.NaN);
            if (!Double.isNaN(v) && !Double.isInfinite(v) && v >= 0.0) {
                parsedCutoffs.put(cleanKey, v);
            }
        }
        return parsedCutoffs;
    }

    public static List<EveAdminModels.AdminExamItem> parseExamList(JSONArray arr) {
        List<EveAdminModels.AdminExamItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String imgUrl = EveAdminSystemModels.clean(o, "imageUrl", "");
            String avUrl = EveAdminSystemModels.clean(o, "avatarUrl", imgUrl);
            String avEmoji = EveAdminSystemModels.clean(o, "avatarEmoji", "");
            int avColor = o.isNull("avatarColor") ? -1 : o.optInt("avatarColor", -1);
            String genPrompt = EveAdminSystemModels.clean(o, "generationPrompt", "");
            String aiPromptVal = EveAdminSystemModels.clean(o, "aiPrompt", genPrompt);
            Map<String, Double> parsedCutoffs = parseFlexibleCutoffs(o.optJSONObject("cutoffs"));
            Map<String, Double> parsedOfficialCutoffs = parseFlexibleCutoffs(
                    o.optJSONObject("officialCutoffs") != null
                            ? o.optJSONObject("officialCutoffs")
                            : o.optJSONObject("official_cutoffs"));
            int qCount = o.optInt("questionCount", 20);
            String negText = EveAdminSystemModels.clean(o, "negativeMarkingText", "0");
            EveAdminModels.MarkingRules markingRules = EveAdminModels.MarkingRules.fromJson(
                    o.optJSONObject("markingRules") != null
                            ? o.optJSONObject("markingRules")
                            : o.optJSONObject("marking_rules"),
                    qCount,
                    negText);
            List<EveAdminModels.ExamSectionItem> sections = EveAdminModels.ExamSectionItem.parseList(
                    o.optJSONArray("sections"));

            int bankQCount = o.has("questionBankCount")
                    ? Math.max(0, o.optInt("questionBankCount", 0))
                    : (o.has("bankQuestionCount")
                            ? Math.max(0, o.optInt("bankQuestionCount", 0))
                            : (o.has("bank_question_count") ? Math.max(0, o.optInt("bank_question_count", 0)) : -1));
            int liveTestCount = o.has("liveTestCount") ? Math.max(0, o.optInt("liveTestCount", 0)) : -1;
            int totalTestCount = o.has("totalTestCount") ? Math.max(0, o.optInt("totalTestCount", 0)) : -1;
            int subExamCount = o.has("subExamCount") ? Math.max(0, o.optInt("subExamCount", 0)) : -1;
            String defaultCutoffMode = parsedCutoffs.isEmpty() ? "off" : "manual";

            out.add(new EveAdminModels.AdminExamItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examName", "Untitled Exam"),
                    EveAdminSystemModels.clean(o, "category", "General"),
                    o.optInt("timeLimitMinutes", 30),
                    qCount,
                    EveAdminSystemModels.clean(o, "testNumber", "Test 1"),
                    negText,
                    EveAdminSystemModels.clean(o, "publishMode", "inherit"),
                    genPrompt,
                    EveAdminSystemModels.clean(o, "parentExamId", ""),
                    EveAdminSystemModels.clean(o, "syllabusFileName", ""),
                    EveAdminSystemModels.clean(o, "syllabusUrl", ""),
                    imgUrl,
                    avUrl,
                    avEmoji,
                    avColor,
                    aiPromptVal,
                    EveAdminSystemModels.clean(o, "aiLanguage", "bilingual"),
                    EveAdminSystemModels.clean(o, "aiDifficulty", "mixed"),
                    parsedCutoffs,
                    o.optBoolean("autoGenerationEnabled", false),
                    EveAdminSystemModels.clean(o, "autoGenTime", "00:00"),
                    EveAdminSystemModels.clean(o, "lastGeneratedDate", ""),
                    EveAdminSystemModels.clean(o, "lastGenerationStatus", "idle"),
                    EveAdminSystemModels.clean(o, "lastGenerationError", ""),
                    o.optLong("lastGenerationTime", 0L),
                    o.optLong("syllabusSizeBytes", 0L),
                    o.optLong("syllabusUploadedAt", 0L),
                    o.optInt("displayOrder", 0),
                    Math.max(1, Math.min(10, o.optInt("autoGenCount", o.optInt("auto_gen_count", 1)))),
                    org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.fromJson(
                            o.optJSONObject("leaderboardTheme") != null
                                    ? o.optJSONObject("leaderboardTheme")
                                    : o.optJSONObject("leaderboard_theme")),
                    bankQCount,
                    o.optInt("easyEveryNTests", o.optInt("easy_every_n_tests", 0)),
                    EveAdminSystemModels.clean(o, "syllabusOutline", EveAdminSystemModels.clean(o, "syllabus_outline", "")),
                    o.has("topicCount")
                            ? Math.max(0, o.optInt("topicCount", 0))
                            : (o.has("topic_count") ? Math.max(0, o.optInt("topic_count", 0)) : -1),
                    o.optBoolean("topicAutoGenEnabled", o.optInt("topic_auto_gen_enabled", 0) != 0),
                    o.optInt("topicQuestionsPerTest", o.optInt("topic_questions_per_test", 20)),
                    o.optInt("topicTargetSetsPerTopic", o.optInt("topic_target_sets_per_topic", 3)),
                    o.optInt("topicDailyCount", o.optInt("topic_daily_count", 1)),
                    o.optInt("consecutiveGenFailures", o.optInt("consecutive_gen_failures", 0)),
                    o.optInt("topicConsecutiveGenFailures", o.optInt("topic_consecutive_gen_failures", 0)),
                    EveAdminSystemModels.clean(o, "lastFullGeneratedDate", EveAdminSystemModels.clean(o, "last_full_generated_date", "")),
                    EveAdminSystemModels.clean(o, "lastTopicGeneratedDate", EveAdminSystemModels.clean(o, "last_topic_generated_date", "")),
                    o.optLong("lastManualGeneratedAt", o.optLong("last_manual_generated_at", 0L)),
                    EveAdminSystemModels.clean(o, "officialSyllabusUrl", EveAdminSystemModels.clean(o, "official_syllabus_url", "")),
                    EveAdminSystemModels.clean(o, "syllabusHash", EveAdminSystemModels.clean(o, "syllabus_hash", "")),
                    o.optLong("syllabusCheckedAt", o.optLong("syllabus_checked_at", 0L)),
                    liveTestCount,
                    totalTestCount,
                    subExamCount,
                    EveAdminSystemModels.clean(o, "accessRule", EveAdminSystemModels.clean(o, "access_rule", "free")),
                    o.optInt("freeMockLimit", o.optInt("free_mock_limit", 0)),
                    EveAdminSystemModels.clean(o, "targetExamDate", EveAdminSystemModels.clean(o, "target_exam_date", "")),
                    o.optBoolean("enableFullTests", o.optInt("enable_full_tests", 1) != 0),
                    o.optBoolean("enableTopicTests", o.optInt("enable_topic_tests", 1) != 0),
                    o.optBoolean("enablePyqTests", o.optInt("enable_pyq_tests", 1) != 0),
                    o.optBoolean("enableLeaderboard", o.optInt("enable_leaderboard", 1) != 0),
                    EveAdminSystemModels.clean(o, "cutoffMode", EveAdminSystemModels.clean(o, "cutoff_mode", defaultCutoffMode)),
                    o.optInt("officialCutoffYear", o.optInt("official_cutoff_year", 0)),
                    parsedOfficialCutoffs,
                    o.optInt("autoCutoffMinSample", o.optInt("auto_cutoff_min_sample", 30)),
                    o.optLong("deletedAt", o.optLong("deleted_at", 0L)),
                    markingRules,
                    sections,
                    EveAdminSystemModels.clean(o, "customPromptNotes", EveAdminSystemModels.clean(o, "custom_prompt_notes", ""))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.AdminGeneratedTestItem> parseGeneratedTestList(JSONArray arr) {
        List<EveAdminModels.AdminGeneratedTestItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.AdminGeneratedTestItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "examName", ""),
                    EveAdminSystemModels.clean(o, "testNumber", ""),
                    EveAdminSystemModels.clean(o, "title", ""),
                    EveAdminSystemModels.clean(o, "status", "draft"),
                    o.optInt("questionCount", 0),
                    o.optLong("generatedAt", 0L),
                    EveAdminSystemModels.clean(o, "validationError", ""),
                    EveAdminSystemModels.clean(o, "avatarUrl", ""),
                    EveAdminSystemModels.clean(o, "avatarEmoji", ""),
                    o.isNull("avatarColor") ? -1 : o.optInt("avatarColor", -1),
                    EveAdminSystemModels.clean(o, "promptUsed", ""),
                    EveAdminSystemModels.clean(o, "syllabusUsed", ""),
                    EveAdminSystemModels.clean(o, "aiProvider", ""),
                    EveAdminSystemModels.clean(o, "aiModel", ""),
                    EveAdminSystemModels.clean(o, "topicId", EveAdminSystemModels.clean(o, "topic_id", "")),
                    EveAdminSystemModels.clean(o, "topicTitle", ""),
                    EveAdminSystemModels.clean(o, "testKind", EveAdminSystemModels.clean(o, "test_kind", "full")),
                    EveAdminSystemModels.clean(o, "cycleTag", EveAdminSystemModels.clean(o, "cycle_tag", "")),
                    EveAdminSystemModels.clean(o, "reviewStatus", EveAdminSystemModels.clean(o, "review_status", "")),
                    EveAdminSystemModels.clean(o, "reviewNote", EveAdminSystemModels.clean(o, "review_note", "")),
                    o.optInt("timeLimitMinutes", o.optInt("time_limit_minutes", 0)),
                    EveAdminSystemModels.clean(o, "difficulty", ""),
                    EveAdminSystemModels.clean(o, "difficultyMode", EveAdminSystemModels.clean(o, "difficulty_mode", "")),
                    o.optBoolean("hasCustomAvatar", o.optBoolean("has_custom_avatar", false)),
                    EveAdminSystemModels.clean(o, "avatarSource", EveAdminSystemModels.clean(o, "avatar_source", "default")),
                    EveAdminSystemModels.clean(o, "validationStatus", EveAdminSystemModels.clean(o, "validation_status", "")),
                    EveAdminSystemModels.clean(o, "validationReportJson", EveAdminSystemModels.clean(o, "validation_report_json", ""))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.FailedGenerationItem> parseFailedGenerationList(JSONArray arr) {
        List<EveAdminModels.FailedGenerationItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.FailedGenerationItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "examName", "Exam"),
                    EveAdminSystemModels.clean(o, "errorMessage", "Generation failed"),
                    EveAdminSystemModels.clean(o, "source", "manual"),
                    o.optInt("questionCount", 0),
                    o.optLong("timestamp", 0L)
            ));
        }
        return out;
    }

    public static List<EveAdminModels.AdminQuestionItem> parseQuestionList(JSONArray arr) {
        List<EveAdminModels.AdminQuestionItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.AdminQuestionItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "questionText", ""),
                    EveAdminSystemModels.clean(o, "optionA", ""),
                    EveAdminSystemModels.clean(o, "optionB", ""),
                    EveAdminSystemModels.clean(o, "optionC", ""),
                    EveAdminSystemModels.clean(o, "optionD", ""),
                    EveAdminSystemModels.clean(o, "correctAnswer", ""),
                    EveAdminSystemModels.clean(o, "explanation", ""),
                    EveAdminSystemModels.clean(o, "topic", ""),
                    o.optBoolean("isPyq", o.optInt("isPyq", 0) == 1),
                    o.optInt("pyqYear", 0),
                    EveAdminSystemModels.clean(o, "pyqPaper", ""),
                    EveAdminSystemModels.clean(o, "questionTextHi", ""),
                    EveAdminSystemModels.clean(o, "optionAHi", ""),
                    EveAdminSystemModels.clean(o, "optionBHi", ""),
                    EveAdminSystemModels.clean(o, "optionCHi", ""),
                    EveAdminSystemModels.clean(o, "optionDHi", ""),
                    EveAdminSystemModels.clean(o, "explanationHi", ""),
                    o.optBoolean("isFlagged", false),
                    o.optInt("flagCount", 0)
            ));
        }
        return out;
    }

    private static List<EveAdminModels.DiscoveredTopicItem> parseDiscoveredTopics(JSONArray arr) {
        List<EveAdminModels.DiscoveredTopicItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String title = EveAdminSystemModels.clean(o, "title", "");
            if (title.isEmpty()) continue;
            out.add(new EveAdminModels.DiscoveredTopicItem(
                    title,
                    EveAdminSystemModels.clean(o, "unitName", EveAdminSystemModels.clean(o, "unit_name", "")),
                    o.optInt("weight", o.optInt("syllabusWeight", 0))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.DiscoveredExamBlueprint> parseDiscoveredBlueprints(JSONArray arr) {
        List<EveAdminModels.DiscoveredExamBlueprint> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = EveAdminSystemModels.clean(o, "examName", "");
            if (name.isEmpty()) continue;
            Map<String, Double> cutoffs = new LinkedHashMap<>();
            JSONObject cObj = o.optJSONObject("cutoffs");
            if (cObj != null) {
                for (String k : new String[] { "General", "OBC", "SC", "ST", "EWS" }) {
                    if (cObj.has(k) && !cObj.isNull(k)) {
                        double v = cObj.optDouble(k, Double.NaN);
                        if (!Double.isNaN(v) && !Double.isInfinite(v) && v >= 0.0) {
                            cutoffs.put(k, v);
                        }
                    }
                }
            }
            List<EveAdminModels.DiscoveredSubExamItem> subExams = new ArrayList<>();
            JSONArray subArr = o.optJSONArray("subExams");
            if (subArr != null) {
                for (int j = 0; j < subArr.length(); j++) {
                    JSONObject s = subArr.optJSONObject(j);
                    if (s == null) continue;
                    String sName = EveAdminSystemModels.clean(s, "examName", "");
                    if (sName.isEmpty()) continue;
                    subExams.add(new EveAdminModels.DiscoveredSubExamItem(
                            sName,
                            s.optInt("timeLimitMinutes", 120),
                            s.optInt("questionCount", 100),
                            EveAdminSystemModels.clean(s, "negativeMarkingText", "1/3"),
                            EveAdminSystemModels.clean(s, "syllabusOutline", ""),
                            parseDiscoveredTopics(s.optJSONArray("topics"))
                    ));
                }
            }
            out.add(new EveAdminModels.DiscoveredExamBlueprint(
                    name,
                    EveAdminSystemModels.clean(o, "category", "Competitive"),
                    o.optInt("timeLimitMinutes", 120),
                    o.optInt("questionCount", 100),
                    EveAdminSystemModels.clean(o, "negativeMarkingText", "1/3"),
                    "bilingual",
                    "",
                    cutoffs,
                    EveAdminSystemModels.clean(o, "syllabusOutline", ""),
                    subExams,
                    parseDiscoveredTopics(o.optJSONArray("topics"))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.ExamTopicItem> parseExamTopics(JSONArray arr) {
        List<EveAdminModels.ExamTopicItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            List<String> subtopics = new ArrayList<>();
            JSONArray subArr = o.optJSONArray("subtopics");
            if (subArr != null) {
                for (int j = 0; j < subArr.length(); j++) {
                    String s = subArr.optString(j, "").trim();
                    if (!s.isEmpty()) subtopics.add(s);
                }
            }
            out.add(new EveAdminModels.ExamTopicItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examId", EveAdminSystemModels.clean(o, "exam_id", "")),
                    EveAdminSystemModels.clean(o, "title", ""),
                    EveAdminSystemModels.clean(o, "unitName", EveAdminSystemModels.clean(o, "unit_name", "")),
                    o.optInt("syllabusWeight", o.optInt("syllabus_weight", 0)),
                    o.optInt("sortOrder", o.optInt("sort_order", i)),
                    o.optBoolean("isActive", o.optInt("is_active", 1) != 0),
                    o.optInt("testCount", 0),
                    o.optInt("questionCount", 0),
                    EveAdminSystemModels.clean(o, "difficultyOverride", EveAdminSystemModels.clean(o, "difficulty_override", "")),
                    o.optLong("lastGeneratedAt", o.optLong("last_generated_at", 0L)),
                    subtopics,
                    EveAdminSystemModels.clean(o, "weightSource", EveAdminSystemModels.clean(o, "weight_source", "")),
                    EveAdminSystemModels.clean(o, "pyqYearsUsed", EveAdminSystemModels.clean(o, "pyq_years_used", "")),
                    o.optInt("recommendedQuestions", o.optInt("recommended_questions", 25))
            ));
        }
        return out;
    }

    public static EveAdminModels.QuestionFreshnessSummary parseFreshnessSummary(JSONObject o) {
        if (o == null) {
            return new EveAdminModels.QuestionFreshnessSummary("", 0, 0, 100.0, 0, 0, 0, null);
        }
        List<EveAdminModels.DuplicatePairItem> pairs = new ArrayList<>();
        JSONArray arr = o.optJSONArray("duplicatePairs");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p == null) continue;
                pairs.add(new EveAdminModels.DuplicatePairItem(
                        EveAdminSystemModels.clean(p, "questionId", ""),
                        EveAdminSystemModels.clean(p, "duplicateOfId", ""),
                        p.optDouble("similarityScore", 0.0),
                        EveAdminSystemModels.clean(p, "sourceType", "bank"),
                        EveAdminSystemModels.clean(p, "questionText", ""),
                        EveAdminSystemModels.clean(p, "matchedQuestionText", ""),
                        EveAdminSystemModels.clean(p, "topic", ""),
                        EveAdminSystemModels.clean(p, "depthLevel", "standard")
                ));
            }
        }
        return new EveAdminModels.QuestionFreshnessSummary(
                EveAdminSystemModels.clean(o, "examId", ""),
                o.optInt("totalQuestions", 0),
                o.optInt("uniqueCount", 0),
                o.optDouble("uniquenessPct", 100.0),
                o.optInt("duplicateCount", 0),
                o.optInt("twistedCount", 0),
                o.optInt("deepCount", 0),
                pairs
        );
    }

    public static EveAdminModels.ExamHealthSummary parseExamHealthSummary(JSONObject o) {
        if (o == null) {
            return new EveAdminModels.ExamHealthSummary("", 0, 0, 0, 0, "", "", 0.0, 0, 0L, 0L, 0, 0, false, false);
        }
        JSONObject weak = o.optJSONObject("weakestTopic");
        String weakId = weak != null ? EveAdminSystemModels.clean(weak, "topicId", "") : "";
        String weakTitle = weak != null ? EveAdminSystemModels.clean(weak, "title", "") : "";
        double weakPct = weak != null ? weak.optDouble("avgScorePct", 0.0) : 0.0;
        int weakAttempts = weak != null ? weak.optInt("attempts", 0) : 0;
        return new EveAdminModels.ExamHealthSummary(
                EveAdminSystemModels.clean(o, "examId", ""),
                o.optInt("bankSize", 0),
                o.optInt("totalTopics", 0),
                o.optInt("coveredTopics", 0),
                o.optInt("topicCoveragePct", 0),
                weakId,
                weakTitle,
                weakPct,
                weakAttempts,
                o.optLong("nextFullRunAt", 0L),
                o.optLong("nextTopicRunAt", 0L),
                o.optInt("consecutiveFailures", 0),
                o.optInt("topicConsecutiveFailures", 0),
                o.optBoolean("autoPaused", false),
                o.optBoolean("topicAutoPaused", false),
                o.optLong("lastTestUploadAt", o.optLong("last_test_upload_at", 0L)),
                o.optInt("pendingReviewCount", o.optInt("pending_review_count", 0))
        );
    }
}
