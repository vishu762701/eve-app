package org.telegram.ui.eve.admin;


import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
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
        public final List<Integer> uniqueSourceRows;
        public final List<String> invalidRows;
        public final List<String> inFileDuplicates;
        public final List<String> existingBankDuplicates;
        public final List<Integer> skippedBankSourceRows;
        public final boolean exceededRowCap;

        public BulkImportAnalysis(
                String format,
                int totalRows,
                JSONArray uniqueValidQuestions,
                List<String> invalidRows,
                List<String> inFileDuplicates,
                List<String> existingBankDuplicates) {
            this(format, totalRows, uniqueValidQuestions, Collections.emptyList(),
                    invalidRows, inFileDuplicates, existingBankDuplicates, Collections.emptyList(), false);
        }

        public BulkImportAnalysis(
                String format,
                int totalRows,
                JSONArray uniqueValidQuestions,
                List<Integer> uniqueSourceRows,
                List<String> invalidRows,
                List<String> inFileDuplicates,
                List<String> existingBankDuplicates,
                List<Integer> skippedBankSourceRows,
                boolean exceededRowCap) {
            this.format = format;
            this.totalRows = totalRows;
            this.uniqueValidQuestions = uniqueValidQuestions != null ? uniqueValidQuestions : new JSONArray();
            this.uniqueSourceRows = uniqueSourceRows != null ? uniqueSourceRows : Collections.emptyList();
            this.invalidRows = invalidRows != null ? invalidRows : Collections.emptyList();
            this.inFileDuplicates = inFileDuplicates != null ? inFileDuplicates : Collections.emptyList();
            this.existingBankDuplicates = existingBankDuplicates != null ? existingBankDuplicates : Collections.emptyList();
            this.skippedBankSourceRows = skippedBankSourceRows != null ? skippedBankSourceRows : Collections.emptyList();
            this.exceededRowCap = exceededRowCap;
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
        return EveAdminQuestionImport.analyzeWithDuplicates(rawInput, examId, existingNormalizedStems);
    }

    @NonNull
    public static List<JSONArray> splitIntoChunks(@Nullable JSONArray questions, int maxChunkSize) {
        List<EveAdminQuestionImport.ImportChunk> chunks =
                EveAdminQuestionImport.splitIntoByteAwareChunks(
                        "",
                        questions,
                        null,
                        maxChunkSize,
                        EveAdminQuestionImport.MAX_CHUNK_UTF8_BYTES);
        List<JSONArray> out = new ArrayList<>(chunks.size());
        for (EveAdminQuestionImport.ImportChunk chunk : chunks) {
            out.add(chunk.questions);
        }
        return out;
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
        EveAdminQuestionImport.StrictParseResult strict = EveAdminQuestionImport.parseStrict(rawInput, examId);
        return new EveAdminDialogs.BulkImportParseResult(strict.validQuestions, strict.errors, strict.format);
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
