package org.telegram.ui.eve.admin;

import android.text.TextUtils;

import androidx.annotation.NonNull;

import org.telegram.messenger.R;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Pure structural builder for the Leaf Exam {@code Syllabus} tab in {@link EveAdminExamDetailFragment}.
 */
final class EveAdminExamDetailSyllabusTabHelper {

    private EveAdminExamDetailSyllabusTabHelper() {
    }

    /**
     * EVE-P3-4A R3: Never infer "Synced" from URL + non-empty hash alone (e.g. outline hash,
     * unverified upload, or stale metadata). Require server-verified flag + real PDF ref + 64-hex SHA-256.
     */
    @NonNull
    static String resolveOfficialUrlBadge(@NonNull EveAdminModels.AdminExamItem exam) {
        boolean hasOfficialUrl = !TextUtils.isEmpty(exam.officialSyllabusUrl);
        if (!hasOfficialUrl) {
            return "Set URL";
        }
        boolean hasPdfFile = org.telegram.ui.eve.exams.EvePdfHelper.isValidStoredSyllabusPdfRef(exam.syllabusUrl);
        boolean hasSha256 = !TextUtils.isEmpty(exam.syllabusHash) && exam.syllabusHash.trim().length() == 64;
        boolean serverVerified = exam.markingRules != null && exam.markingRules.officialVerified;
        if (hasPdfFile && hasSha256 && serverVerified) {
            return "Verified";
        }
        if (hasPdfFile) {
            return "Unverified";
        }
        return "URL Set";
    }

    static void fill(
            @NonNull ArrayList<UItem> items,
            @NonNull EveAdminModels.AdminExamItem exam,
            @NonNull List<EveAdminModels.AdminGeneratedTestItem> allTests,
            @NonNull List<EveAdminModels.ExamTopicItem> examTopics,
            @NonNull String syllabusSummaryText,
            boolean topicsLoading,
            boolean ingestPdfBusy,
            boolean canManageExams,
            boolean canSyllabusPdf,
            boolean canIngestSyllabus,
            boolean canTopics) {
        boolean hasOfficialUrl = !TextUtils.isEmpty(exam.officialSyllabusUrl);
        boolean hasPdfFile = org.telegram.ui.eve.exams.EvePdfHelper.isValidStoredSyllabusPdfRef(exam.syllabusUrl);
        boolean hasValidPdfSummary = hasPdfFile
                && !TextUtils.isEmpty(syllabusSummaryText)
                && !syllabusSummaryText.startsWith("No syllabus PDF attached");
        boolean hasPdf = hasValidPdfSummary;
        boolean hasOutline = !TextUtils.isEmpty(exam.syllabusOutline);

        ArrayList<UItem> syllabusRows = new ArrayList<>();
        if (canManageExams) {
            syllabusRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_AI_FETCH_SYLLABUS,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_search,
                    "Fetch Official Syllabus (AI)",
                    "Find via official search, paste URL, or pick local PDF (<=15 MB)",
                    "AI"));
            syllabusRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_OFFICIAL_SYLLABUS_URL,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_link,
                    "Official Syllabus URL",
                    EveAdminExamDetailFragment.formatOfficialSyllabusSubtitle(exam),
                    resolveOfficialUrlBadge(exam)));
        }
        if (canSyllabusPdf) {
            String syllabusSub;
            String syllabusBadge;
            if (hasPdf) {
                syllabusSub = syllabusSummaryText;
                syllabusBadge = "PDF \u2713";
            } else if (hasPdfFile) {
                syllabusSub = !TextUtils.isEmpty(exam.syllabusFileName) ? exam.syllabusFileName.trim() : "Syllabus PDF attached";
                syllabusBadge = "PDF \u2713";
            } else if (hasOutline) {
                String outline = exam.syllabusOutline.trim();
                syllabusSub = "No PDF attached \u2022 Outline: " + (outline.length() > 75 ? outline.substring(0, 72) + "..." : outline);
                syllabusBadge = "Upload";
            } else {
                syllabusSub = "No PDF attached \u2014 fetch official PDF or upload";
                syllabusBadge = "Upload";
            }
            syllabusRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_SYLLABUS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_folders,
                    "Syllabus PDF",
                    syllabusSub,
                    syllabusBadge));
        }
        if (canManageExams) {
            String outlineSnippet = hasOutline
                    ? (exam.syllabusOutline.trim().length() > 90
                            ? exam.syllabusOutline.trim().substring(0, 87) + "..."
                            : exam.syllabusOutline.trim())
                    : "Review or paste structured syllabus text";
            syllabusRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_EDIT_SYLLABUS_OUTLINE,
                    IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                    R.drawable.msg_edit,
                    "Syllabus Outline",
                    outlineSnippet,
                    hasOutline ? (exam.syllabusOutline.trim().length() + " ch") : "Edit"));
        }
        if (hasPdf && canIngestSyllabus) {
            syllabusRows.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_INGEST_SYLLABUS_PDF,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_view_file,
                    ingestPdfBusy ? "Ingesting PDF Text..." : "Ingest PDF Text",
                    "Extract readable syllabus text into editable outline",
                    ingestPdfBusy ? "Wait" : "Extract"));
        }
        if (!syllabusRows.isEmpty()) {
            items.add(UItem.asHeader("Syllabus & Outline"));
            items.addAll(syllabusRows);
            items.add(UItem.asShadow(null));
        }

        if (canTopics) {
            HashSet<String> coveredTopicIds = new HashSet<>();
            for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
                if (t != null && exam.id.equals(t.examId) && !TextUtils.isEmpty(t.topicId)) {
                    coveredTopicIds.add(t.topicId);
                }
            }
            int activeTopicCount = 0;
            int coveredCount = 0;
            for (EveAdminModels.ExamTopicItem topic : examTopics) {
                if (topic == null || !topic.isActive) continue;
                activeTopicCount++;
                if (topic.testCount > 0 || coveredTopicIds.contains(topic.id)) {
                    coveredCount++;
                }
            }
            int missingCount = Math.max(0, activeTopicCount - coveredCount);
            String topicsSub;
            if (topicsLoading && examTopics.isEmpty()) {
                topicsSub = "Loading syllabus topics...";
            } else if (examTopics.isEmpty()) {
                topicsSub = "No topics yet \u2014 tap Manage Topics to add";
            } else {
                topicsSub = activeTopicCount + " active \u2022 " + coveredCount + " covered \u2022 " + missingCount + " missing";
            }

            items.add(UItem.asHeader("Topics"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    EveAdminExamDetailFragment.ID_TOPICS_HUB,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_folders,
                    "Manage Topics",
                    topicsSub,
                    examTopics.isEmpty() ? "Open" : String.valueOf(activeTopicCount)));
            items.add(UItem.asShadow(null));
        }
    }
}
