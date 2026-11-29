package org.telegram.ui.eve.admin;

import org.telegram.ui.ActionBar.BaseFragment;

import java.util.Collections;
import java.util.List;

/**
 * Compatibility facade over split admin dialog workflows:
 * {@link EveAdminExamDialogs}, {@link EveAdminQuestionDialogs}, and {@link EveAdminOperationsDialogs}.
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

    public static void showCreateOrEditExamDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem existing,
            Runnable onSaved) {
        EveAdminExamDialogs.showCreateOrEditExamDialog(fragment, repo, existing, onSaved);
    }

    public static void showDuplicateExamDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem source,
            Runnable onSaved) {
        EveAdminExamDialogs.showDuplicateExamDialog(fragment, repo, source, onSaved);
    }

    public static void showGenerateTestDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminExamItem> exams,
            Runnable onGenerated) {
        EveAdminExamDialogs.showGenerateTestDialog(fragment, repo, exams, onGenerated);
    }

    public static void showGeneratedTestsManager(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminGeneratedTestItem> tests,
            Runnable onMutated) {
        EveAdminExamDialogs.showGeneratedTestsManager(fragment, repo, tests, onMutated);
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

    public static void showStudentSearchDialog(BaseFragment fragment, EveAdminRepository repo, Runnable onMutated) {
        EveAdminOperationsDialogs.showStudentSearchDialog(fragment, repo, onMutated);
    }

    public static void showPricingAndUpiDialog(BaseFragment fragment, EveAdminRepository repo, Runnable onSaved) {
        EveAdminOperationsDialogs.showPricingAndUpiDialog(fragment, repo, onSaved);
    }

    public static void showTransactionsDialog(BaseFragment fragment, EveAdminRepository repo) {
        EveAdminOperationsDialogs.showTransactionsDialog(fragment, repo);
    }

    public static void showAdminsManager(BaseFragment fragment, EveAdminRepository repo, Runnable onMutated) {
        EveAdminOperationsDialogs.showAdminsManager(fragment, repo, onMutated);
    }

    public static void showAuditLogDialog(BaseFragment fragment, EveAdminRepository repo) {
        EveAdminOperationsDialogs.showAuditLogDialog(fragment, repo);
    }

    public static void showPremiumUsersDialog(BaseFragment fragment, EveAdminRepository repo, Runnable onMutated) {
        EveAdminOperationsDialogs.showPremiumUsersDialog(fragment, repo, onMutated);
    }

    public static void showGenerationJobsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.GenerationJobItem> generationJobs,
            Runnable onRetried) {
        EveAdminOperationsDialogs.showGenerationJobsDialog(fragment, repo, generationJobs, onRetried);
    }

    public static void showCreateSubExamDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem parentExam,
            Runnable onCreated) {
        EveAdminExamDialogs.showCreateSubExamDialog(fragment, repo, parentExam, onCreated);
    }
}
