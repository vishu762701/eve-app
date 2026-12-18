package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;

import org.telegram.messenger.R;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure structural builder for the Leaf Exam {@code Tests} tab in {@link EveAdminExamDetailFragment}.
 */
final class EveAdminExamDetailTestsTabHelper {

    private EveAdminExamDetailTestsTabHelper() {
    }

    static void fill(
            @NonNull ArrayList<UItem> items,
            @NonNull EveAdminModels.AdminExamItem exam,
            @NonNull List<EveAdminModels.AdminGeneratedTestItem> allTests,
            @NonNull EveAdminExamDetailFragment.ExamTestCountSummary testSummary,
            boolean loadingCatalog,
            boolean canManageExams,
            boolean canSyllabusPdf,
            boolean canGeneratedTests,
            boolean canQuestionBank) {
        EveAdminExamDetailFragment.ReadinessStatus readiness =
                EveAdminExamDetailFragment.computeReadinessStatus(exam, testSummary.directTests);
        if (!readiness.isAllReady()) {
            String setupSub = EveAdminExamDetailFragment.buildCompactSetupSubtitle(
                    readiness, canManageExams, canSyllabusPdf, canGeneratedTests);
            if (!setupSub.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        EveAdminExamDetailFragment.ID_SETUP_READINESS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_info,
                        "Setup Checklist",
                        setupSub,
                        readiness.completedCount() + "/4"));
                items.add(UItem.asShadow(null));
            }
        }

        int fullMockCount = 0;
        int topicWiseCount = 0;
        int pyqCount = 0;
        int pendingCount = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t == null || !exam.id.equals(t.examId)) continue;
            if (t.isPyq()) pyqCount++;
            else if (t.isTopicWise()) topicWiseCount++;
            else fullMockCount++;
            if (EveAdminGeneratedTestsReviewFragment.classifyReviewTab(t)
                    == EveAdminGeneratedTestsReviewFragment.TAB_PENDING) {
                pendingCount++;
            }
        }
        int totalDirectTests = fullMockCount + topicWiseCount + pyqCount;

        ArrayList<UItem> testRows = new ArrayList<>();
        if (canGeneratedTests) {
            if (pendingCount > 0) {
                testRows.add(SettingsActivity.SettingCell.Factory.of(
                        EveAdminExamDetailFragment.ID_PENDING_REVIEW_ROW,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_recent,
                        "Pending Review",
                        pendingCount + (pendingCount == 1 ? " test awaiting approval" : " tests awaiting approval"),
                        String.valueOf(pendingCount)));
            }
            testRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_FULL_MOCKS_ROW,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_list,
                    "Full Mocks",
                    fullMockCount > 0 ? "View & manage full-length mock tests" : "No full mocks yet",
                    String.valueOf(fullMockCount)));
            testRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_TOPIC_TESTS_ROW,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_folders,
                    "Topic-Wise Tests",
                    topicWiseCount > 0 ? "View & manage syllabus topic tests" : "No topic-wise tests yet",
                    String.valueOf(topicWiseCount)));
            testRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_PYQ_TESTS_ROW,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_calendar2,
                    "PYQ Papers",
                    pyqCount > 0 ? "View & manage previous year question papers" : "No PYQ papers yet",
                    String.valueOf(pyqCount)));
        }
        if (canQuestionBank) {
            String qBankTitle = exam.bankQuestionCount >= 0
                    ? ("Question Bank (" + exam.bankQuestionCount + ")")
                    : "Question Bank";
            testRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_QUESTION_BANK,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_view_file,
                    qBankTitle,
                    "Add, edit & bulk import questions",
                    exam.bankQuestionCount >= 0 ? String.valueOf(exam.bankQuestionCount) : null));
        }
        if (canGeneratedTests) {
            testRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_CREATE_WITH_GEMINI,
                    IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                    R.drawable.msg_openin,
                    "Create Test with Gemini",
                    "Pick Full Mock, Topic-Wise, or PYQ, copy command & launch Gemini",
                    "Gemini"));
        }

        if (!testRows.isEmpty()) {
            items.add(UItem.asHeader("Tests & Question Bank"));
            items.addAll(testRows);
            if (loadingCatalog && totalDirectTests == 0) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            } else if (canGeneratedTests && totalDirectTests == 0) {
                items.add(UItem.asShadow("No tests created yet."));
            } else {
                items.add(UItem.asShadow(null));
            }
        }
    }
}
