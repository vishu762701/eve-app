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
            Map<String, Double> parsedCutoffs = new LinkedHashMap<>();
            JSONObject cObj = o.optJSONObject("cutoffs");
            if (cObj != null) {
                String[] keys = new String[] { "General", "OBC", "SC", "ST", "EWS" };
                for (String k : keys) {
                    if (cObj.has(k) && !cObj.isNull(k)) {
                        double v = cObj.optDouble(k, Double.NaN);
                        if (!Double.isNaN(v) && !Double.isInfinite(v) && v >= 0.0) {
                            parsedCutoffs.put(k, v);
                        }
                    }
                }
            }
            out.add(new EveAdminModels.AdminExamItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examName", "Untitled Exam"),
                    EveAdminSystemModels.clean(o, "category", "General"),
                    o.optInt("timeLimitMinutes", 30),
                    o.optInt("questionCount", 20),
                    EveAdminSystemModels.clean(o, "testNumber", "Test 1"),
                    EveAdminSystemModels.clean(o, "negativeMarkingText", "0"),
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
                    o.has("bankQuestionCount")
                            ? Math.max(0, o.optInt("bankQuestionCount", 0))
                            : (o.has("bank_question_count") ? Math.max(0, o.optInt("bank_question_count", 0)) : -1)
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
                    EveAdminSystemModels.clean(o, "aiModel", "")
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
}
