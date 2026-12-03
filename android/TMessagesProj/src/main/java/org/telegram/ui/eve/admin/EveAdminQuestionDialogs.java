package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Question Bank picker, pure CSV/JSON bulk import validator/chunker,
 * question field validation, and navigation helpers to native Question Editor
 * and 2-step Bulk Import fragments.
 */
public final class EveAdminQuestionDialogs {

    public static final int MAX_QUESTION_LEN = 2000;
    public static final int MAX_OPTION_LEN = 500;
    public static final int MAX_EXPLANATION_LEN = 3000;
    public static final int MAX_TOPIC_LEN = 120;
    public static final int BATCH_CHUNK_LIMIT = 300;

    private EveAdminQuestionDialogs() {
    }

    public static final class QuestionValidationErrors {
        public String questionError = "";
        public String optionAError = "";
        public String optionBError = "";
        public String optionCError = "";
        public String optionDError = "";
        public String answerError = "";
        public String topicError = "";
        public String explanationError = "";
        public String pyqError = "";

        public boolean isValid() {
            return questionError.isEmpty()
                    && optionAError.isEmpty()
                    && optionBError.isEmpty()
                    && optionCError.isEmpty()
                    && optionDError.isEmpty()
                    && answerError.isEmpty()
                    && topicError.isEmpty()
                    && explanationError.isEmpty()
                    && pyqError.isEmpty();
        }

        @NonNull
        public String firstSummary() {
            for (String e : new String[] {
                    questionError, optionAError, optionBError, optionCError, optionDError,
                    answerError, topicError, explanationError, pyqError }) {
                if (!e.isEmpty()) return e;
            }
            return "";
        }
    }

    @NonNull
    public static QuestionValidationErrors validateQuestionFields(
            @Nullable String questionText,
            @Nullable String optA,
            @Nullable String optB,
            @Nullable String optC,
            @Nullable String optD,
            @Nullable String correctAnswer,
            @Nullable String topic,
            @Nullable String explanation,
            boolean isPyq,
            @Nullable String pyqYearRaw) {
        QuestionValidationErrors errs = new QuestionValidationErrors();
        String q = questionText != null ? questionText.trim() : "";
        String a = optA != null ? optA.trim() : "";
        String b = optB != null ? optB.trim() : "";
        String c = optC != null ? optC.trim() : "";
        String d = optD != null ? optD.trim() : "";
        String ans = correctAnswer != null ? correctAnswer.trim().toUpperCase(Locale.US) : "";
        String top = topic != null ? topic.trim() : "";
        String exp = explanation != null ? explanation.trim() : "";

        if (q.isEmpty()) {
            errs.questionError = "Question text is required.";
        } else if (q.length() > MAX_QUESTION_LEN) {
            errs.questionError = "Question text cannot exceed " + MAX_QUESTION_LEN + " characters.";
        }

        if (a.isEmpty()) errs.optionAError = "Option A is required.";
        else if (a.length() > MAX_OPTION_LEN) errs.optionAError = "Option A max " + MAX_OPTION_LEN + " chars.";

        if (b.isEmpty()) errs.optionBError = "Option B is required.";
        else if (b.length() > MAX_OPTION_LEN) errs.optionBError = "Option B max " + MAX_OPTION_LEN + " chars.";

        if (c.isEmpty()) errs.optionCError = "Option C is required.";
        else if (c.length() > MAX_OPTION_LEN) errs.optionCError = "Option C max " + MAX_OPTION_LEN + " chars.";

        if (d.isEmpty()) errs.optionDError = "Option D is required.";
        else if (d.length() > MAX_OPTION_LEN) errs.optionDError = "Option D max " + MAX_OPTION_LEN + " chars.";

        if (errs.optionAError.isEmpty() && errs.optionBError.isEmpty()
                && errs.optionCError.isEmpty() && errs.optionDError.isEmpty()) {
            Map<String, String> seen = new HashMap<>();
            String[] keys = new String[] { a, b, c, d };
            String[] labels = new String[] { "A", "B", "C", "D" };
            for (int i = 0; i < 4; i++) {
                String norm = keys[i].toLowerCase(Locale.US);
                if (seen.containsKey(norm)) {
                    String msg = "Must be distinct from Option " + seen.get(norm) + ".";
                    if (i == 1) errs.optionBError = msg;
                    else if (i == 2) errs.optionCError = msg;
                    else if (i == 3) errs.optionDError = msg;
                } else {
                    seen.put(norm, labels[i]);
                }
            }
        }

        if (!"A".equals(ans) && !"B".equals(ans) && !"C".equals(ans) && !"D".equals(ans)) {
            errs.answerError = "Select correct answer A, B, C, or D.";
        }
        if (top.length() > MAX_TOPIC_LEN) {
            errs.topicError = "Topic cannot exceed " + MAX_TOPIC_LEN + " characters.";
        }
        if (exp.length() > MAX_EXPLANATION_LEN) {
            errs.explanationError = "Explanation cannot exceed " + MAX_EXPLANATION_LEN + " characters.";
        }
        if (isPyq && pyqYearRaw != null && !pyqYearRaw.trim().isEmpty()) {
            try {
                int yr = Integer.parseInt(pyqYearRaw.trim());
                if (yr < 1950 || yr > 2035) {
                    errs.pyqError = "Enter a PYQ year between 1950 and 2035.";
                }
            } catch (NumberFormatException ex) {
                errs.pyqError = "PYQ year must be a 4-digit number.";
            }
        }
        return errs;
    }

    public static final class BulkImportAnalysis {
        public final String format;
        public final int totalRows;
        public final JSONArray uniqueValidQuestions;
        public final List<String> invalidRows;
        public final List<String> inFileDuplicates;
        public final List<String> existingBankDuplicates;

        public BulkImportAnalysis(
                String format,
                int totalRows,
                JSONArray uniqueValidQuestions,
                List<String> invalidRows,
                List<String> inFileDuplicates,
                List<String> existingBankDuplicates) {
            this.format = format;
            this.totalRows = totalRows;
            this.uniqueValidQuestions = uniqueValidQuestions != null ? uniqueValidQuestions : new JSONArray();
            this.invalidRows = invalidRows != null ? invalidRows : Collections.emptyList();
            this.inFileDuplicates = inFileDuplicates != null ? inFileDuplicates : Collections.emptyList();
            this.existingBankDuplicates = existingBankDuplicates != null ? existingBankDuplicates : Collections.emptyList();
        }
    }

    @NonNull
    public static String normalizeQuestionStem(@Nullable String raw) {
        if (raw == null) return "";
        return raw.trim()
                .toLowerCase(Locale.US)
                .replaceAll("^\\s*(?:q\\.?\\s*)?\\d+\\s*[.):-]\\s*", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    @NonNull
    public static BulkImportAnalysis analyzeBulkImportWithDuplicates(
            @Nullable String rawInput,
            @Nullable String examId,
            @Nullable Set<String> existingNormalizedStems) {
        EveAdminDialogs.BulkImportParseResult parsed = parseBulkQuestionsInput(rawInput, examId);
        Set<String> bankSet = existingNormalizedStems != null ? existingNormalizedStems : Collections.emptySet();
        Set<String> inFileSet = new HashSet<>();
        JSONArray uniqueOut = new JSONArray();
        List<String> inFileDupes = new ArrayList<>();
        List<String> existingDupes = new ArrayList<>();

        for (int i = 0; i < parsed.validQuestions.length(); i++) {
            JSONObject obj = parsed.validQuestions.optJSONObject(i);
            if (obj == null) continue;
            int rowNum = obj.optInt("_sourceRow", i + 1);
            String qText = obj.optString("questionText", "");
            String norm = normalizeQuestionStem(qText);
            if (norm.isEmpty()) continue;
            String preview = qText.length() > 48 ? qText.substring(0, 48) + "..." : qText;
            if (inFileSet.contains(norm)) {
                inFileDupes.add("Row #" + rowNum + " duplicate in input: " + preview);
                continue;
            }
            if (bankSet.contains(norm)) {
                existingDupes.add("Row #" + rowNum + " already exists in exam bank: " + preview);
                continue;
            }
            inFileSet.add(norm);
            JSONObject clean = new JSONObject();
            try {
                for (java.util.Iterator<String> it = obj.keys(); it.hasNext();) {
                    String k = it.next();
                    if (!"_sourceRow".equals(k)) {
                        clean.put(k, obj.get(k));
                    }
                }
            } catch (Exception ignored) {}
            uniqueOut.put(clean);
        }

        int total = parsed.validQuestions.length() + parsed.errors.size();
        return new BulkImportAnalysis(
                parsed.format,
                total,
                uniqueOut,
                parsed.errors,
                inFileDupes,
                existingDupes);
    }

    @NonNull
    public static List<JSONArray> splitIntoChunks(@Nullable JSONArray questions, int maxChunkSize) {
        List<JSONArray> chunks = new ArrayList<>();
        if (questions == null || questions.length() == 0) {
            return chunks;
        }
        int limit = Math.max(1, Math.min(BATCH_CHUNK_LIMIT, maxChunkSize));
        JSONArray current = new JSONArray();
        for (int i = 0; i < questions.length(); i++) {
            JSONObject obj = questions.optJSONObject(i);
            if (obj == null) continue;
            current.put(obj);
            if (current.length() >= limit) {
                chunks.add(current);
                current = new JSONArray();
            }
        }
        if (current.length() > 0) {
            chunks.add(current);
        }
        return chunks;
    }

    @NonNull
    public static String buildCsvTemplate() {
        return "questionText,optionA,optionB,optionC,optionD,correctAnswer,explanation,topic,isPyq,pyqYear,pyqPaper,questionTextHi,optionAHi,optionBHi,optionCHi,optionDHi,explanationHi\n"
                + "\"Which Article guarantees Equality before Law?\",\"Article 14\",\"Article 19\",\"Article 21\",\"Article 32\",\"A\",\"Article 14 ensures equality before law.\",\"Polity\",true,2022,\"SSC CGL Tier 1\",\"विधि के समक्ष समता किस अनुच्छेद में है?\",\"अनुच्छेद 14\",\"अनुच्छेद 19\",\"अनुच्छेद 21\",\"अनुच्छेद 32\",\"अनुच्छेद 14 विधि के समक्ष समता प्रदान करता है।\"\n";
    }

    @NonNull
    public static String buildJsonTemplate() {
        return "[\n"
                + "  {\n"
                + "    \"questionText\": \"Which Article guarantees Equality before Law?\",\n"
                + "    \"optionA\": \"Article 14\",\n"
                + "    \"optionB\": \"Article 19\",\n"
                + "    \"optionC\": \"Article 21\",\n"
                + "    \"optionD\": \"Article 32\",\n"
                + "    \"correctAnswer\": \"A\",\n"
                + "    \"explanation\": \"Article 14 ensures equality before law.\",\n"
                + "    \"topic\": \"Polity\",\n"
                + "    \"isPyq\": true,\n"
                + "    \"pyqYear\": 2022,\n"
                + "    \"pyqPaper\": \"SSC CGL Tier 1\",\n"
                + "    \"questionTextHi\": \"विधि के समक्ष समता किस अनुच्छेद में है?\",\n"
                + "    \"optionAHi\": \"अनुच्छेद 14\",\n"
                + "    \"optionBHi\": \"अनुच्छेद 19\",\n"
                + "    \"optionCHi\": \"अनुच्छेद 21\",\n"
                + "    \"optionDHi\": \"अनुच्छेद 32\",\n"
                + "    \"explanationHi\": \"अनुच्छेद 14 विधि के समक्ष समता प्रदान करता है।\"\n"
                + "  }\n"
                + "]\n";
    }

    public static void showQuestionBankPicker(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminExamItem> exams) {
        if (fragment == null) return;
        EveAdminUiChrome.safePresentFragment(fragment, new EveAdminExamPickerFragment(
                "Question Bank",
                "Pick exam",
                EveAdminControlCenterActivity.KEY_LAST_QUESTIONS_EXAM_ID,
                exams,
                (pickerFragment, picked, allExams) -> EveAdminUiChrome.safePresentFragment(pickerFragment,
                        new EveAdminQuestionsFragment(picked), true)));
    }

    public static EveAdminDialogs.BulkImportParseResult parseBulkQuestionsInput(String rawInput, String examId) {
        String raw = rawInput != null ? rawInput.trim() : "";
        List<String> errors = new ArrayList<>();
        JSONArray out = new JSONArray();
        if (raw.isEmpty()) {
            errors.add("Input is empty.");
            return new EveAdminDialogs.BulkImportParseResult(out, errors, "empty");
        }
        if (raw.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject q = arr.optJSONObject(i);
                    if (q == null) {
                        errors.add("Row #" + (i + 1) + ": item is not a JSON object.");
                        continue;
                    }
                    String qText = q.optString("questionText", "").trim();
                    String optA = q.optString("optionA", "").trim();
                    String optB = q.optString("optionB", "").trim();
                    String optC = q.optString("optionC", "").trim();
                    String optD = q.optString("optionD", "").trim();
                    String ans = q.optString("correctAnswer", "A").trim().toUpperCase(Locale.US);
                    String topic = q.optString("topic", "").trim();
                    String exp = q.optString("explanation", "").trim();
                    boolean isPyq = q.optBoolean("isPyq", q.optInt("isPyq", 0) == 1);
                    String pyqYearStr = q.optInt("pyqYear", 0) > 0 ? String.valueOf(q.optInt("pyqYear")) : "";
                    QuestionValidationErrors val = validateQuestionFields(
                            qText, optA, optB, optC, optD, ans, topic, exp, isPyq, pyqYearStr);
                    if (!val.isValid()) {
                        errors.add("Row #" + (i + 1) + ": " + val.firstSummary());
                        continue;
                    }
                    JSONObject copy = new JSONObject(q.toString());
                    if (!copy.has("examId") || copy.optString("examId").trim().isEmpty()) {
                        copy.put("examId", examId != null ? examId : "");
                    }
                    copy.put("correctAnswer", ans);
                    copy.put("_sourceRow", i + 1);
                    out.put(copy);
                }
                return new EveAdminDialogs.BulkImportParseResult(out, errors, "JSON");
            } catch (Exception e) {
                errors.add("Invalid JSON array: " + e.getMessage());
                return new EveAdminDialogs.BulkImportParseResult(out, errors, "JSON");
            }
        }

        List<List<String>> rows = parseCsvRows(raw);
        if (rows.isEmpty()) {
            errors.add("No CSV rows found.");
            return new EveAdminDialogs.BulkImportParseResult(out, errors, "CSV");
        }
        int startIdx = 0;
        List<String> first = rows.get(0);
        if (!first.isEmpty() && first.get(0).toLowerCase(Locale.US).contains("question")) {
            startIdx = 1;
        }
        for (int r = startIdx; r < rows.size(); r++) {
            List<String> cols = rows.get(r);
            int displayRow = r + 1;
            if (cols.size() < 6) {
                errors.add("CSV row #" + displayRow + ": expected at least 6 columns (question, A, B, C, D, answer).");
                continue;
            }
            String qText = cols.get(0).trim();
            String optA = cols.get(1).trim();
            String optB = cols.get(2).trim();
            String optC = cols.get(3).trim();
            String optD = cols.get(4).trim();
            String ans = cols.get(5).trim().toUpperCase(Locale.US);
            String explanation = cols.size() > 6 ? cols.get(6).trim() : "";
            String topic = cols.size() > 7 ? cols.get(7).trim() : "";
            String isPyqRaw = cols.size() > 8 ? cols.get(8).trim().toLowerCase(Locale.US) : "";
            boolean isPyq = "true".equals(isPyqRaw) || "1".equals(isPyqRaw) || "yes".equals(isPyqRaw);
            String pyqYearRaw = cols.size() > 9 ? cols.get(9).trim() : "";
            String pyqPaper = cols.size() > 10 ? cols.get(10).trim() : "";
            String qHi = cols.size() > 11 ? cols.get(11).trim() : "";
            String aHi = cols.size() > 12 ? cols.get(12).trim() : "";
            String bHi = cols.size() > 13 ? cols.get(13).trim() : "";
            String cHi = cols.size() > 14 ? cols.get(14).trim() : "";
            String dHi = cols.size() > 15 ? cols.get(15).trim() : "";
            String expHi = cols.size() > 16 ? cols.get(16).trim() : "";

            QuestionValidationErrors val = validateQuestionFields(
                    qText, optA, optB, optC, optD, ans, topic, explanation, isPyq, pyqYearRaw);
            if (!val.isValid()) {
                errors.add("CSV row #" + displayRow + ": " + val.firstSummary());
                continue;
            }
            int pyqYear = 0;
            if (!pyqYearRaw.isEmpty()) {
                try { pyqYear = Integer.parseInt(pyqYearRaw); } catch (NumberFormatException ignored) {}
            }
            try {
                JSONObject obj = new JSONObject();
                obj.put("examId", examId != null ? examId : "");
                obj.put("questionText", qText);
                obj.put("optionA", optA);
                obj.put("optionB", optB);
                obj.put("optionC", optC);
                obj.put("optionD", optD);
                obj.put("correctAnswer", ans);
                obj.put("explanation", explanation);
                obj.put("topic", topic);
                obj.put("isPyq", isPyq);
                obj.put("pyqYear", isPyq ? pyqYear : 0);
                obj.put("pyqPaper", isPyq ? pyqPaper : "");
                obj.put("questionTextHi", qHi);
                obj.put("optionAHi", aHi);
                obj.put("optionBHi", bHi);
                obj.put("optionCHi", cHi);
                obj.put("optionDHi", dHi);
                obj.put("explanationHi", expHi);
                obj.put("_sourceRow", displayRow);
                out.put(obj);
            } catch (Exception ignored) {
            }
        }
        return new EveAdminDialogs.BulkImportParseResult(out, errors, "CSV");
    }

    private static List<List<String>> parseCsvRows(String input) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < input.length() && input.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                currentRow.add(field.toString());
                field.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < input.length() && input.charAt(i + 1) == '\n') {
                    i++;
                }
                currentRow.add(field.toString());
                field.setLength(0);
                boolean anyNonEmpty = false;
                for (String c : currentRow) {
                    if (!c.trim().isEmpty()) {
                        anyNonEmpty = true;
                        break;
                    }
                }
                if (anyNonEmpty) {
                    rows.add(currentRow);
                }
                currentRow = new ArrayList<>();
            } else {
                field.append(ch);
            }
        }
        currentRow.add(field.toString());
        boolean anyNonEmpty = false;
        for (String c : currentRow) {
            if (!c.trim().isEmpty()) {
                anyNonEmpty = true;
                break;
            }
        }
        if (anyNonEmpty) {
            rows.add(currentRow);
        }
        return rows;
    }

    public static void showBulkImportQuestionsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            Runnable onImported) {
        showBulkImportQuestionsDialog(fragment, repo, exam, "", null, onImported);
    }

    public static void showBulkImportQuestionsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            String prefillText,
            Runnable onPickFile,
            Runnable onImported) {
        if (fragment == null) return;
        EveAdminUiChrome.safePresentFragment(fragment, new EveAdminBulkImportFragment(exam, prefillText, onImported));
    }

    public static void showQuestionActions(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            EveAdminModels.AdminQuestionItem q,
            Runnable onMutated) {
        showEditQuestionDialog(fragment, repo, exam, q, onMutated);
    }

    public static void showEditQuestionDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            EveAdminModels.AdminQuestionItem existing,
            Runnable onSaved) {
        if (fragment == null) return;
        EveAdminUiChrome.safePresentFragment(fragment, new EveAdminQuestionEditorFragment(exam, existing, null, onSaved));
    }
}
