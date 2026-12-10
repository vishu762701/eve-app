package org.telegram.ui.eve.admin;

import org.telegram.ui.ActionBar.BaseFragment;

import java.util.Collections;
import java.util.List;

/**
 * Compatibility facade over question bank and bulk-import dialog helpers ({@link EveAdminQuestionDialogs}).
 */
public final class EveAdminDialogs {

    public static final class BulkImportParseResult {
        public final org.json.JSONArray validQuestions;
        public final List<String> errors;
        public final String format;

        public BulkImportParseResult(org.json.JSONArray validQuestions, List<String> errors, String format) {
            this.validQuestions = validQuestions != null ? validQuestions : new org.json.JSONArray();
            this.errors = errors != null ? errors : Collections.emptyList();
            this.format = format != null ? format : "unknown";
        }
    }

    private EveAdminDialogs() {
    }

    public static void showQuestionBankPicker(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminExamItem> exams) {
        EveAdminQuestionDialogs.showQuestionBankPicker(fragment, repo, exams);
    }

    public static BulkImportParseResult parseBulkQuestionsInput(String rawInput, String examId) {
        return EveAdminQuestionDialogs.parseBulkQuestionsInput(rawInput, examId);
    }

    public static void showBulkImportQuestionsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            Runnable onImported) {
        EveAdminQuestionDialogs.showBulkImportQuestionsDialog(fragment, repo, exam, onImported);
    }

    public static void showBulkImportQuestionsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            String prefillText,
            Runnable onPickFile,
            Runnable onImported) {
        EveAdminQuestionDialogs.showBulkImportQuestionsDialog(fragment, repo, exam, prefillText, onPickFile, onImported);
    }

    public static void showQuestionActions(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            EveAdminModels.AdminQuestionItem q,
            Runnable onMutated) {
        EveAdminQuestionDialogs.showQuestionActions(fragment, repo, exam, q, onMutated);
    }

    public static void showEditQuestionDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            EveAdminModels.AdminQuestionItem existing,
            Runnable onSaved) {
        EveAdminQuestionDialogs.showEditQuestionDialog(fragment, repo, exam, existing, onSaved);
    }
}
