package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamTestsFragment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Hub management screen for a single Exam or Sub-Exam.
 * Sections: Exam Avatar Header, Exam Content, Exam Settings, Auto-Generation,
 * Visibility & Status (Pause/Archive/Duplicate), Sub-Exams, and Strict Typed-Name Delete.
 */
public class EveAdminExamDetailFragment extends BaseFragment {

    private static final int REQ_PICK_SYLLABUS_PDF = 6402;
    private static final int MAX_SYLLABUS_BYTES = 18 * 1024 * 1024;

    private static final int ID_ANIMATE_DP = 97;
    private static final int ID_PLAYBACK_MODE = 98;

    private static final int ID_MOCK_TESTS = 101;
    private static final int ID_APPLY_DP_ALL_TESTS = 109;
    private static final int ID_QUESTION_BANK = 102;
    private static final int ID_SYLLABUS = 103;
    private static final int ID_EDIT_SETTINGS = 201;
    private static final int ID_LEADERBOARD_APPEARANCE = 213;

    private static final int ID_AUTO_GEN_SWITCH = 208;
    private static final int ID_PICK_DAILY_TIME = 209;
    private static final int ID_AUTO_GEN_COUNT = 212;
    private static final int ID_LAST_RUN_STATUS = 210;
    private static final int ID_GENERATE_TEST = 202;
    private static final int ID_OPEN_REVIEW_QUEUE = 211;
    private static final int ID_ASSEMBLE_FROM_BANK = 207;

    private static final int ID_PREVIEW_STUDENT = 203;
    private static final int ID_TOGGLE_PUBLISH = 204;
    private static final int ID_TOGGLE_ARCHIVE = 205;
    private static final int ID_DUPLICATE = 206;

    private static final int ID_DELETE_EXAM = 301;
    private static final int ID_ADD_SUB_EXAM = 350;
    private static final int BASE_SUB_EXAM_ID = 1200;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Runnable onExamMutated;
    private EveAdminModels.AdminExamItem exam;
    private List<EveAdminModels.AdminExamItem> allExams = Collections.emptyList();
    private List<EveAdminModels.AdminExamItem> childSubExams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> allTests = Collections.emptyList();
    private UniversalRecyclerView listView;
    private ExamAvatarHeaderView headerView;
    private EveTelegramAvatarPicker avatarPicker;
    private boolean avatarPickTargetsAllTests = false;
    private boolean destroyed = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reloadCatalog);

    public EveAdminExamDetailFragment(
            EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> initialTests,
            @Nullable Runnable onExamMutated) {
        this.exam = exam;
        this.allTests = initialTests != null ? initialTests : Collections.emptyList();
        this.onExamMutated = onExamMutated;
    }

    public static final class ExamTestCountSummary {
        public final int directTests;
        public final int subExamTests;

        public ExamTestCountSummary(int directTests, int subExamTests) {
            this.directTests = directTests;
            this.subExamTests = subExamTests;
        }

        @NonNull
        public String badgeLabel() {
            if (directTests == 0 && subExamTests > 0) {
                return "0 direct \u2022 " + subExamTests + " sub";
            }
            return String.valueOf(directTests);
        }

        @NonNull
        public String subtitleLabel() {
            if (subExamTests > 0) {
                return directTests + " direct on this exam \u2022 " + subExamTests + " across sub-exams";
            }
            return "Manage & schedule tests for this exam";
        }
    }

    @NonNull
    public static ExamTestCountSummary computeExamTestSummary(
            @NonNull String examId,
            @NonNull List<EveAdminModels.AdminExamItem> subExams,
            @NonNull List<EveAdminModels.AdminGeneratedTestItem> tests) {
        int direct = 0;
        int subCount = 0;
        HashSet<String> subIds = new HashSet<>();
        for (EveAdminModels.AdminExamItem s : subExams) {
            if (s != null && !TextUtils.isEmpty(s.id)) subIds.add(s.id);
        }
        for (EveAdminModels.AdminGeneratedTestItem t : tests) {
            if (t == null) continue;
            if (examId.equals(t.examId)) {
                direct++;
            } else if (subIds.contains(t.examId)) {
                subCount++;
            }
        }
        return new ExamTestCountSummary(direct, subCount);
    }

    @NonNull
    public static String formatNegativeMarkingRule(@Nullable String rawText) {
        String clean = rawText != null ? rawText.trim() : "";
        if (clean.isEmpty() || "0".equals(clean) || "0.0".equals(clean)) {
            return "No negative marking";
        }
        return "-" + clean + " per wrong answer";
    }

    @NonNull
    public static String buildExamSettingsSummary(@NonNull EveAdminModels.AdminExamItem exam) {
        String mode = EveAdminDialogUi.formatPublishModeLabel(exam.publishMode);
        String neg = TextUtils.isEmpty(exam.negativeMarkingText) || "0".equals(exam.negativeMarkingText)
                ? "0 neg"
                : ("-" + exam.negativeMarkingText + " neg");
        return String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %s \u2022 %s",
                exam.timeLimitMinutes, exam.questionCount, neg, mode);
    }

    public static boolean doesDeleteConfirmationMatch(@Nullable String examName, @Nullable String typedInput) {
        String expected = EveAnimatedEmojiHelper.stripMarkupToPlainText(examName).trim();
        String typed = typedInput != null ? typedInput.trim() : "";
        return !expected.isEmpty() && expected.equals(typed);
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && exam != null && super.onFragmentCreate();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected boolean useFadeDrawableForActionBar() {
        return false;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null) {
            allExams = cached.exams;
            if (allTests.isEmpty()) {
                allTests = cached.generatedTests;
            }
        }

        headerView = new ExamAvatarHeaderView(context, getResourceProvider(), this::showAvatarPickerDialog);
        headerView.bind(exam);
        avatarPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
            @Override
            public void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap) {
                if (avatarPickTargetsAllTests) {
                    avatarPickTargetsAllTests = false;
                    applyCustomDpToAllTests(imageBytes, mimeType, null);
                } else {
                    uploadAvatarBytes(imageBytes, mimeType, null);
                }
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                if (avatarPickTargetsAllTests) {
                    avatarPickTargetsAllTests = false;
                    applyCustomDpToAllTests(fallbackPngBytes, mimeType, descriptor);
                } else {
                    uploadAvatarBytes(fallbackPngBytes, mimeType, descriptor);
                }
            }

            @Override
            public void onAnimatedStickerAvatarCaptured(
                    long stickersetId,
                    long stickersetAccessHash,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickerId, backgroundColors);
                if (avatarPickTargetsAllTests) {
                    avatarPickTargetsAllTests = false;
                    applyCustomDpToAllTests(fallbackPngBytes, mimeType, descriptor);
                } else {
                    uploadAvatarBytes(fallbackPngBytes, mimeType, descriptor);
                }
            }

            @Override
            public void onAvatarRemoved() {
                avatarPickTargetsAllTests = false;
                resetExamAvatar();
            }
        });

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                exam.examName,
                buildSubtitle(),
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                () -> {
                    if (headerView != null) {
                        headerView.updateColors();
                    }
                }
        );
        listView = chrome.listView;

        fragmentView = chrome.rootView;
        reloadCatalog();
        return chrome.rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (avatarPicker != null) {
            avatarPicker.onResume();
        }
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        if (avatarPicker != null) {
            avatarPicker.onPause();
        }
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        autoSync.destroy();
        if (avatarPicker != null) {
            avatarPicker.destroy();
            avatarPicker = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK_SYLLABUS_PDF && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            uploadPickedSyllabusPdf(data.getData());
            return;
        }
        if (avatarPicker != null) {
            avatarPicker.onActivityResult(requestCode, resultCode, data);
        }
        super.onActivityResultFragment(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        if (avatarPicker != null) {
            avatarPicker.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
        super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
    }

    private String buildSubtitle() {
        String status = exam.isArchived() ? "Archived" : (exam.isPaused() ? "Paused" : "Live");
        return String.format(Locale.US, "%s \u2022 %d min \u2022 %d Qs \u2022 %s",
                exam.category, exam.timeLimitMinutes, exam.questionCount, status);
    }

    private void reloadCatalog() {
        if (destroyed || exam == null) return;
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed || data == null) return;
                autoSync.markSynced();
                allExams = data.exams;
                allTests = data.generatedTests;
                for (EveAdminModels.AdminExamItem item : data.exams) {
                    if (exam.id.equals(item.id)) {
                        exam = item;
                        break;
                    }
                }
                EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, exam.examName, buildSubtitle());
                updateList();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                autoSync.markSynced();
                String err = message != null && !message.trim().isEmpty() ? message : "Unable to refresh exam details.";
                EveErrorReporter.reportAsyncFailure("EveAdminExamDetailFragment", "reloadCatalog", err, httpStatus);
                BulletinFactory.of(EveAdminExamDetailFragment.this).createErrorBulletin(err).show();
            }
        });
    }

    private void notifyParentAndReload() {
        repo.invalidateCache();
        reloadCatalog();
        if (onExamMutated != null) {
            onExamMutated.run();
        }
    }

    private void updateList() {
        if (headerView != null && exam != null) {
            headerView.bind(exam);
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private int countTestsForExamId(String targetExamId) {
        int count = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (targetExamId.equals(t.examId)) {
                count++;
            }
        }
        return count;
    }

    private List<EveAdminModels.AdminExamItem> computeChildSubExams() {
        if (exam == null || !exam.parentExamId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<EveAdminModels.AdminExamItem> children = new ArrayList<>();
        for (EveAdminModels.AdminExamItem item : allExams) {
            if (item != null && exam.id.equals(item.parentExamId.trim())) {
                children.add(item);
            }
        }
        return children;
    }

    private String buildSyllabusSummary() {
        if (TextUtils.isEmpty(exam.syllabusFileName)) {
            return "No syllabus PDF attached";
        }
        StringBuilder sb = new StringBuilder(exam.syllabusFileName);
        if (exam.syllabusSizeBytes > 0L) {
            sb.append(" \u2022 ").append(AndroidUtilities.formatFileSize(exam.syllabusSizeBytes));
        }
        if (exam.syllabusUploadedAtMs > 0L) {
            sb.append(" \u2022 ").append(EveAdminUiChrome.formatDateTime(exam.syllabusUploadedAtMs));
        }
        return sb.toString();
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        childSubExams = computeChildSubExams();
        ExamTestCountSummary testSummary = computeExamTestSummary(exam.id, childSubExams, allTests);

        // Avatar Profile Header Card (single Set Photo/Emoji control lives cleanly here)
        items.add(UItem.asCustom(headerView));
        EveAnimatedEmojiHelper.AnimatedAvatarSpec examAnimSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(exam.avatarEmoji);
        if (examAnimSpec != null) {
            items.add(UItem.asButtonCheck(
                    ID_ANIMATE_DP,
                    "Animate DP",
                    EveAdminDialogUi.formatAnimateDpRowSubtitle(examAnimSpec))
                    .setChecked(examAnimSpec.isAnimationEnabled()));
            if (examAnimSpec.isAnimationEnabled()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_PLAYBACK_MODE,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_emoji_activities,
                        "Animation Playback",
                        "When students open this exam",
                        EveAnimatedEmojiHelper.getPlaybackModeLabel(examAnimSpec.playbackMode)));
            }
        }
        items.add(UItem.asShadow(null));

        // Card 1: Exam Content & Settings
        items.add(UItem.asHeader("Exam Content"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_MOCK_TESTS,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_list,
                "Mock Tests",
                testSummary.subtitleLabel(),
                testSummary.badgeLabel()));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_APPLY_DP_ALL_TESTS,
                IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                R.drawable.msg_photos,
                "Apply DP to All Mock Tests",
                testSummary.directTests > 0
                        ? ("Update avatar on all " + testSummary.directTests + " mock test" + (testSummary.directTests == 1 ? "" : "s"))
                        : "Set a shared avatar for mock tests in this exam",
                testSummary.directTests > 0 ? String.valueOf(testSummary.directTests) : null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_QUESTION_BANK,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_edit,
                "Question Bank",
                "Add, edit, AI-format & bulk import",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SYLLABUS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_folders,
                "Syllabus PDF",
                buildSyllabusSummary(),
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EDIT_SETTINGS,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.msg_settings,
                "Exam settings",
                buildExamSettingsSummary(exam),
                "Edit"));
        boolean hasLbOverride = exam.leaderboardTheme != null && exam.leaderboardTheme.hasCustomIcons();
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LEADERBOARD_APPEARANCE,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_palette,
                "Leaderboard Appearance",
                hasLbOverride ? "Custom podium icons active for this exam" : "Inheriting global leaderboard appearance",
                hasLbOverride ? "Custom" : "Global"));
        items.add(UItem.asShadow(null));

        // Card 2: Auto-Generation & AI Studio
        items.add(UItem.asHeader("Auto-Generation"));
        items.add(UItem.asCheck(ID_AUTO_GEN_SWITCH, "Daily Auto-Generation").setChecked(exam.autoGenerationEnabled));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PICK_DAILY_TIME,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_calendar2,
                "Next Daily Run Time",
                exam.autoGenerationEnabled
                        ? ("Scheduled daily at " + exam.autoGenTime + " IST")
                        : "Daily auto-generation is currently off",
                exam.autoGenTime + " IST"));
        items.add(UItem.asButton(
                ID_AUTO_GEN_COUNT,
                "Tests per Run",
                formatAutoGenCountLabel(exam.autoGenCount)));
        String lastRunLabel = !TextUtils.isEmpty(exam.lastGenerationStatus) ? exam.lastGenerationStatus : "idle";
        String lastRunTime = exam.lastGenerationTimeMs > 0L
                ? EveAdminUiChrome.formatDateTime(exam.lastGenerationTimeMs)
                : exam.lastGeneratedDate;
        String lastRunSub = !TextUtils.isEmpty(exam.lastGenerationError)
                ? (exam.lastGenerationError + (!TextUtils.isEmpty(lastRunTime) ? (" \u2022 " + lastRunTime) : ""))
                : (!TextUtils.isEmpty(lastRunTime) ? ("Recorded " + lastRunTime) : "No run recorded yet");
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LAST_RUN_STATUS,
                "failed".equalsIgnoreCase(lastRunLabel) ? IconBackgroundColors.RED.top : IconBackgroundColors.GREEN.top,
                "failed".equalsIgnoreCase(lastRunLabel) ? IconBackgroundColors.RED.bottom : IconBackgroundColors.GREEN.bottom,
                "failed".equalsIgnoreCase(lastRunLabel) ? R.drawable.msg_warning : R.drawable.msg_stats,
                "Last Run Result",
                lastRunSub,
                lastRunLabel.toUpperCase(Locale.US)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_GENERATE_TEST,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_bot,
                "AI Prompt Studio",
                "Edit master prompt, language, difficulty & generate now",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_OPEN_REVIEW_QUEUE,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_view_file,
                "Test Review Queue",
                "Approve pending AI drafts or inspect generation errors",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ASSEMBLE_FROM_BANK,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_add,
                "Assemble Test from Question Bank",
                "Builds a new test from verified questions, no AI cost",
                null));
        items.add(UItem.asShadow(null));

        // Card 3: Visibility and status
        items.add(UItem.asHeader("Visibility and status"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PREVIEW_STUDENT,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_openin,
                "Preview Student View",
                "Inspect how students see this exam's live tests",
                null));
        boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
        IconBackgroundColors pubBg = canPublish ? IconBackgroundColors.GREEN : IconBackgroundColors.ORANGE;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOGGLE_PUBLISH,
                pubBg.top, pubBg.bottom,
                canPublish ? R.drawable.msg_select : R.drawable.msg_block,
                canPublish ? "Publish Live" : "Pause Exam",
                canPublish ? "Make exam visible to students" : "Pause hides from student catalog without deleting history",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOGGLE_ARCHIVE,
                IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                R.drawable.msg_archive,
                exam.isArchived() ? "Restore from Archive" : "Archive Exam",
                exam.isArchived() ? "Restore exam to Paused state" : "Archive keeps records read-only while hidden from students",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_DUPLICATE,
                IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                R.drawable.msg_copy,
                "Duplicate Exam",
                "Create a paused draft copy of this exam",
                null));
        items.add(UItem.asShadow(
                "Pause hides from students reversibly; Archive retires it read-only; Delete permanently removes all linked content."));

        // Sub-Exams Hierarchy (only for top-level exams)
        if (exam.parentExamId.trim().isEmpty()) {
            items.add(UItem.asHeader("Sub-Exams" + (childSubExams.isEmpty() ? "" : " (" + childSubExams.size() + ")")));
            for (int i = 0; i < childSubExams.size(); i++) {
                EveAdminModels.AdminExamItem sub = childSubExams.get(i);
                int subTests = countTestsForExamId(sub.id);
                String statusBadge = sub.isArchived() ? "Archived" : (sub.isPaused() ? "Paused" : subTests + " tests");
                String meta = String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %s",
                        sub.timeLimitMinutes, sub.questionCount, formatNegativeMarkingRule(sub.negativeMarkingText));
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        BASE_SUB_EXAM_ID + i,
                        sub,
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                sub.id,
                                sub.examName,
                                meta,
                                sub.avatarUrl,
                                sub.avatarEmoji,
                                sub.avatarColor,
                                statusBadge,
                                sub.isPaused() ? EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_ADD_SUB_EXAM,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_add,
                    "+ Add Sub-Exam",
                    "Create a sub-exam under " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                    null));
            items.add(UItem.asShadow(null));
        }

        // Card 4: Danger Zone
        items.add(UItem.asHeader("Danger Zone"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_DELETE_EXAM,
                IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                R.drawable.msg_delete,
                "Delete Exam",
                "Requires typing exact exam name; permanently deletes tests, questions, attempts & syllabus",
                null));
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_ANIMATE_DP: {
                EveAdminDialogUi.handleAnimateDpSplitRowClick(
                        this, exam.avatarEmoji, view, x, this::saveExamAvatarPlayback);
                break;
            }
            case ID_PLAYBACK_MODE:
                EveAdminDialogUi.showAvatarPlaybackPickerDialog(this, exam.avatarEmoji, this::saveExamAvatarPlayback);
                break;
            case ID_MOCK_TESTS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(exam));
                break;
            case ID_APPLY_DP_ALL_TESTS:
                showApplyDpToAllTestsDialog();
                break;
            case ID_QUESTION_BANK:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionsFragment(exam));
                break;
            case ID_SYLLABUS:
                showSyllabusActions();
                break;
            case ID_EDIT_SETTINGS:
                EveAdminDialogs.showCreateOrEditExamDialog(this, repo, exam, this::notifyParentAndReload);
                break;
            case ID_AUTO_GEN_SWITCH:
                saveAutoGenSchedule(!exam.autoGenerationEnabled, exam.autoGenTime);
                break;
            case ID_PICK_DAILY_TIME:
                openDailyTimePicker();
                break;
            case ID_AUTO_GEN_COUNT:
                openTestsPerRunPicker();
                break;
            case ID_LAST_RUN_STATUS:
                if ("failed".equalsIgnoreCase(exam.lastGenerationStatus)) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment(EveAdminGeneratedTestsReviewFragment.TAB_FAILED));
                } else {
                    BulletinFactory.of(this).createSimpleBulletin(
                            R.raw.info,
                            "Last status: " + exam.lastGenerationStatus
                                    + (!TextUtils.isEmpty(exam.lastGeneratedDate) ? (" on " + exam.lastGeneratedDate) : "")).show();
                }
                break;
            case ID_GENERATE_TEST:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPromptFragment(exam, allExams, this::notifyParentAndReload));
                break;
            case ID_OPEN_REVIEW_QUEUE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
                break;
            case ID_ASSEMBLE_FROM_BANK:
                assembleTestFromBank();
                break;
            case ID_PREVIEW_STUDENT:
                EveExamModels.ExamSummary summary = new EveExamModels.ExamSummary(
                        exam.id, exam.examName, exam.timeLimitMinutes, exam.category,
                        exam.questionCount, exam.testNumber, exam.negativeMarkingText,
                        exam.parentExamId, exam.publishMode, exam.lastGenerationTimeMs, 0, exam.testNumber, 0,
                        false, exam.avatarUrl, exam.avatarEmoji, exam.avatarColor,
                        exam.syllabusUrl, exam.syllabusFileName, exam.cutoffs);
                EveAdminUiChrome.safePresentFragment(this, new EveExamTestsFragment(summary));
                break;
            case ID_LEADERBOARD_APPEARANCE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminLeaderboardThemeFragment(exam, this::notifyParentAndReload));
                break;
            case ID_TOGGLE_PUBLISH:
                updatePublishMode((exam.isPaused() || exam.isArchived() || exam.isDraft()) ? "live" : "paused");
                break;
            case ID_TOGGLE_ARCHIVE:
                updatePublishMode(exam.isArchived() ? "paused" : "archived");
                break;
            case ID_DUPLICATE:
                EveAdminDialogs.showDuplicateExamDialog(this, repo, exam, this::notifyParentAndReload);
                break;
            case ID_ADD_SUB_EXAM:
                EveAdminDialogs.showCreateSubExamDialog(this, repo, exam, this::notifyParentAndReload);
                break;
            case ID_DELETE_EXAM:
                confirmSafeDeleteExam();
                break;
            default:
                if (item.id >= BASE_SUB_EXAM_ID) {
                    int idx = item.id - BASE_SUB_EXAM_ID;
                    if (idx >= 0 && idx < childSubExams.size()) {
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(
                                childSubExams.get(idx), allTests, this::notifyParentAndReload));
                    }
                }
                break;
        }
    }

    private void assembleTestFromBank() {
        if (destroyed || exam == null) return;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Assembling test from Question Bank...").show();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject root) {
                if (destroyed) return;
                JSONObject data = root != null ? root.optJSONObject("data") : null;
                int count = data != null ? data.optInt("questionCount", exam.questionCount) : exam.questionCount;
                String tNum = data != null ? data.optString("testNumber", exam.testNumber) : exam.testNumber;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Assembled " + tNum + " (" + count + " Qs)").show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(message != null ? message : "Could not assemble test from Question Bank.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.assembleTestFromBank(token, exam.id, exam.questionCount, exam.testNumber)));
    }

    private void updatePublishMode(String mode) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateExam(token, exam.id, exam.examName, exam.category, exam.timeLimitMinutes,
                    exam.questionCount, exam.negativeMarkingText, mode);
            repo.postSuccess(cb, "Exam set to " + mode);
        });
    }

    private void saveAutoGenSchedule(boolean nextEnabled, String nextTime) {
        if (destroyed || exam == null) return;
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                exam = exam.withExtendedSettings(
                        exam.examName, exam.category, exam.timeLimitMinutes, exam.questionCount,
                        exam.negativeMarkingText, exam.publishMode, exam.cutoffs, nextEnabled, nextTime);
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save schedule.").show();
                updateList();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateExamSettings(token, exam.id, exam.examName, exam.category, exam.timeLimitMinutes,
                    exam.questionCount, exam.negativeMarkingText, exam.publishMode, exam.cutoffs, nextEnabled, nextTime);
            repo.postSuccess(cb, (nextEnabled ? "Daily auto-generation enabled at " : "Daily auto-generation paused (") + nextTime + (nextEnabled ? " IST" : ")"));
        });
    }

    private void openDailyTimePicker() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        int hour = 6;
        int min = 0;
        try {
            String[] parts = (exam.autoGenTime != null ? exam.autoGenTime : "06:00").split(":");
            if (parts.length >= 2) {
                hour = Math.max(0, Math.min(23, Integer.parseInt(parts[0].trim())));
                min = Math.max(0, Math.min(59, Integer.parseInt(parts[1].trim())));
            }
        } catch (Throwable ignored) {}
        new android.app.TimePickerDialog(act, (view, h, m) -> {
            String formatted = String.format(Locale.US, "%02d:%02d", h, m);
            saveAutoGenSchedule(exam.autoGenerationEnabled, formatted);
        }, hour, min, true).show();
    }

    private static String formatAutoGenCountLabel(int count) {
        int clamped = Math.max(1, Math.min(10, count));
        return clamped == 1 ? "1 test" : (clamped + " tests (back-to-back)");
    }

    private void openTestsPerRunPicker() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        final CharSequence[] options = new CharSequence[] {
                "1 test",
                "2 tests (back-to-back)",
                "3 tests (back-to-back)",
                "4 tests (back-to-back)",
                "5 tests (back-to-back)",
                "Custom (1–10)..."
        };
        int[] icons = new int[] {
                R.drawable.msg_list, R.drawable.msg_list, R.drawable.msg_list,
                R.drawable.msg_list, R.drawable.msg_list, R.drawable.msg_edit
        };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Tests per Run",
                options,
                icons,
                which -> {
                    if (which >= 0 && which <= 4) {
                        saveAutoGenCount(which + 1);
                    } else if (which == 5) {
                        openCustomTestsPerRunDialog();
                    }
                });
    }

    private void openCustomTestsPerRunDialog() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(24), dp(8), dp(24), dp(4));

        EditTextBoldCursor input = new EditTextBoldCursor(act);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(exam.autoGenCount));
        input.setSelection(input.getText() != null ? input.getText().length() : 0);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        input.setHint("Enter 1 to 10");
        input.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, rp),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp),
                Theme.getColor(Theme.key_text_RedRegular, rp));
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(act, rp)
                .setTitle("Custom Tests per Run (1–10)")
                .setView(container)
                .setPositiveButton("Save", (d, w) -> {
                    String raw = input.getText() != null ? input.getText().toString().trim() : "";
                    int parsed;
                    try {
                        parsed = Integer.parseInt(raw);
                    } catch (Throwable ignored) {
                        BulletinFactory.of(this).createErrorBulletin("Enter a number between 1 and 10.").show();
                        return;
                    }
                    if (parsed < 1 || parsed > 10) {
                        BulletinFactory.of(this).createErrorBulletin("Enter a number between 1 and 10.").show();
                        return;
                    }
                    saveAutoGenCount(parsed);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(input));
        showDialog(dialog);
    }

    private void saveAutoGenCount(int nextCount) {
        if (destroyed || exam == null) return;
        int clamped = Math.max(1, Math.min(10, nextCount));
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                exam = exam.withAutoGenCount(clamped);
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save Tests per Run.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateExamAutoGenCount(token, exam.id, clamped);
            repo.postSuccess(cb, "Tests per run: " + formatAutoGenCountLabel(clamped));
        });
    }

    private void showSyllabusActions() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        boolean hasSyllabus = !TextUtils.isEmpty(exam.syllabusFileName) || !TextUtils.isEmpty(exam.syllabusUrl);
        List<String> labels = new ArrayList<>();
        List<Integer> iconList = new ArrayList<>();
        List<Boolean> destructiveList = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        labels.add(hasSyllabus ? "Replace / Upload Syllabus PDF" : "Upload Syllabus PDF");
        iconList.add(R.drawable.msg_folders);
        destructiveList.add(false);
        actions.add(this::launchSyllabusPdfPicker);
        if (hasSyllabus) {
            labels.add("View / Download Syllabus PDF");
            iconList.add(R.drawable.msg_download);
            destructiveList.add(false);
            actions.add(() -> org.telegram.ui.eve.exams.EvePdfHelper.downloadSyllabusPdf(
                    this, exam.id, EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                    exam.syllabusUrl, exam.syllabusFileName));
            labels.add("Reassign to Another Exam");
            iconList.add(R.drawable.msg_openin);
            destructiveList.add(false);
            actions.add(this::promptReassignSyllabus);
            labels.add("Remove Syllabus");
            iconList.add(R.drawable.msg_delete);
            destructiveList.add(true);
            actions.add(this::removeSyllabusNow);
        }
        int[] icons = new int[iconList.size()];
        boolean[] destructive = new boolean[destructiveList.size()];
        for (int i = 0; i < iconList.size(); i++) {
            icons[i] = iconList.get(i);
            destructive[i] = destructiveList.get(i);
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Syllabus: " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                labels.toArray(new CharSequence[0]),
                icons,
                destructive,
                idx -> {
                    if (idx >= 0 && idx < actions.size()) {
                        actions.get(idx).run();
                    }
                });
    }

    private void removeSyllabusNow() {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Syllabus removed.").show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.removeSyllabus(token, exam.id);
            repo.postSuccess(cb, null);
        });
    }

    private void launchSyllabusPdfPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        startActivityForResult(Intent.createChooser(intent, "Select Syllabus PDF"), REQ_PICK_SYLLABUS_PDF);
    }

    private void uploadPickedSyllabusPdf(android.net.Uri uri) {
        Activity act = getParentActivity();
        if (act == null || uri == null || exam == null) return;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Uploading Syllabus PDF...").show();
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String fileName) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Syllabus attached: " + fileName).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Syllabus upload failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            final byte[] bytes;
            try {
                bytes = EveAdminExamPromptFragment.readUriBytes(act, uri, MAX_SYLLABUS_BYTES);
            } catch (Exception ex) {
                repo.postError(cb, ex.getMessage() != null ? ex.getMessage() : "Could not read selected PDF.", 0);
                return;
            }
            if (bytes == null || bytes.length == 0) {
                repo.postError(cb, "Could not read selected PDF or file exceeds 18MB.", 0);
                return;
            }
            String fileName = EveAdminExamPromptFragment.resolveFileName(act, uri);
            repo.uploadExamSyllabusPdf(token, exam.id, fileName, bytes);
            repo.postSuccess(cb, fileName);
        });
    }

    private void promptReassignSyllabus() {
        if (allExams.size() < 2) {
            BulletinFactory.of(this).createErrorBulletin("Need at least two exams to reassign syllabus.").show();
            return;
        }
        List<EveAdminModels.AdminExamItem> targets = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (EveAdminModels.AdminExamItem e : allExams) {
            if (!e.id.equals(exam.id)) {
                targets.add(e);
                labels.add(EveAnimatedEmojiHelper.stripMarkupToPlainText(e.examName));
            }
        }
        Activity act = getParentActivity();
        if (act == null || targets.isEmpty()) return;
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Reassign Syllabus To",
                labels.toArray(new CharSequence[0]),
                EveAdminDialogUi.uniformIcons(labels.size(), R.drawable.msg_folders),
                idx -> {
                    EveAdminModels.AdminExamItem target = targets.get(idx);
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            BulletinFactory.of(EveAdminExamDetailFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check,
                                            "Syllabus reassigned to " + EveAnimatedEmojiHelper.stripMarkupToPlainText(target.examName)).show();
                            notifyParentAndReload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            BulletinFactory.of(EveAdminExamDetailFragment.this)
                                    .createErrorBulletin(message).show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.reassignSyllabus(token, exam.id, target.id, exam.syllabusUrl, exam.syllabusFileName);
                        repo.postSuccess(cb, null);
                    });
                });
    }

    private void confirmSafeDeleteExam() {
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                showDeleteExamConfirmDialog(
                        data != null ? data.optInt("attemptCount", 0) : 0,
                        data != null ? data.optInt("testCount", 0) : 0,
                        data != null ? data.optInt("questionCount", 0) : 0,
                        data != null ? data.optInt("subExams", 0) : 0,
                        data != null ? data.optBoolean("isLive", !exam.isPaused() && !exam.isArchived()) : (!exam.isPaused() && !exam.isArchived()));
            }

            @Override
            public void onError(String message, int httpStatus) {
                EveErrorReporter.reportAsyncFailure("EveAdminExamDetailFragment", "fetchExamDeletionInfo", message, httpStatus);
                showDeleteExamConfirmDialog(0, 0, 0, childSubExams != null ? childSubExams.size() : 0,
                        !exam.isPaused() && !exam.isArchived());
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchExamDeletionInfo(token, exam.id)));
    }

    private void showDeleteExamConfirmDialog(int attempts, int tests, int questions, int subExams, boolean isLive) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        String safeName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).trim();

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(22), dp(8), dp(22), dp(8));

        TextView detailsTv = new TextView(act);
        detailsTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        detailsTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        StringBuilder msg = new StringBuilder();
        if (isLive) {
            msg.append("\u26A0 WARNING: This exam is LIVE to students.\n\n");
        }
        msg.append("The following will be permanently deleted (and audit-logged):\n")
                .append("\u2022 Generated tests: ").append(tests).append("\n")
                .append("\u2022 Question bank items: ").append(questions).append("\n")
                .append("\u2022 Student attempts: ").append(attempts).append("\n")
                .append("\u2022 Syllabus PDF: ").append(!TextUtils.isEmpty(exam.syllabusFileName) ? exam.syllabusFileName : "None");
        if (subExams > 0) {
            msg.append("\n\u2022 Sub-exams: ").append(subExams);
        }
        msg.append("\n\nType the exact exam name below to confirm:\n\"").append(safeName).append("\"");
        detailsTv.setText(msg.toString());
        container.addView(detailsTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor confirmInput = new EditTextBoldCursor(act);
        confirmInput.setHint("Type: " + safeName);
        confirmInput.setSingleLine(true);
        confirmInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        confirmInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        confirmInput.setCursorColor(Theme.getColor(Theme.key_text_RedRegular, rp));
        container.addView(confirmInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(act, rp)
                .setTitle("Permanently Delete Exam?")
                .setView(container)
                .setPositiveButton("Delete Forever", (d, w) -> executeDeleteExam())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create();

        dialog.setOnShowListener(d -> {
            View posBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (posBtn != null) {
                posBtn.setEnabled(false);
                posBtn.setAlpha(0.4f);
            }
            confirmInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override
                public void afterTextChanged(Editable s) {
                    boolean matches = doesDeleteConfirmationMatch(safeName, s != null ? s.toString() : "");
                    if (posBtn != null) {
                        posBtn.setEnabled(matches);
                        posBtn.setAlpha(matches ? 1.0f : 0.4f);
                    }
                }
            });
        });
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(confirmInput));
        showDialog(dialog);
    }

    private void executeDeleteExam() {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                repo.invalidateCache();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.ic_delete,
                                "Deleted " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName)).show();
                if (onExamMutated != null) {
                    onExamMutated.run();
                }
                finishFragment();
            }

            @Override
            public void onError(String message, int httpStatus) {
                BulletinFactory.of(EveAdminExamDetailFragment.this).createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.deleteExam(token, exam.id);
            repo.postSuccess(cb, null);
        });
    }

    private void showAvatarPickerDialog() {
        if (avatarPicker == null || exam == null) return;
        avatarPickTargetsAllTests = false;
        avatarPicker.open(exam.hasCustomAvatar());
    }

    private void showApplyDpToAllTestsDialog() {
        if (destroyed || exam == null) return;
        int directCount = computeExamTestSummary(exam.id, Collections.emptyList(), allTests).directTests;
        EveAdminDialogUi.showBulkApplyDpChooserDialog(
                this,
                repo,
                exam,
                directCount,
                () -> {
                    if (avatarPicker != null) {
                        avatarPickTargetsAllTests = true;
                        avatarPicker.open(false);
                    }
                },
                this::notifyParentAndReload);
    }

    private void applyCustomDpToAllTests(byte[] bytes, String mimeType, @Nullable String avatarEmojiDescriptor) {
        if (destroyed || exam == null || bytes == null || bytes.length == 0) return;
        int directCount = computeExamTestSummary(exam.id, Collections.emptyList(), allTests).directTests;
        EveAdminDialogUi.confirmAndUploadBulkMockTestDp(
                this,
                repo,
                exam.id,
                directCount,
                bytes,
                mimeType,
                avatarEmojiDescriptor,
                this::notifyParentAndReload);
    }

    private void saveExamAvatarPlayback(@NonNull String nextDescriptor) {
        if (destroyed || exam == null || TextUtils.isEmpty(nextDescriptor)) return;
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                String nextUrl = data != null ? data.optString("avatarUrl", exam.avatarUrl) : exam.avatarUrl;
                String nextEmoji = data != null ? data.optString("avatarEmoji", nextDescriptor) : nextDescriptor;
                int nextColor = data != null && !data.isNull("avatarColor")
                        ? data.optInt("avatarColor", exam.avatarColor)
                        : exam.avatarColor;
                exam = exam.withAvatar(nextUrl, nextEmoji, nextColor);
                updateList();
                EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(nextEmoji);
                String msg = spec != null && !spec.isAnimationEnabled()
                        ? "Exam DP animation turned OFF"
                        : ("Exam DP playback: " + EveAnimatedEmojiHelper.getPlaybackModeLabel(spec != null ? spec.playbackMode : null));
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to update animation setting.").show();
            }
        };
        Integer colorArg = exam.avatarColor >= 0 ? exam.avatarColor : null;
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.setExamAvatarEmoji(token, exam.id, nextDescriptor, colorArg, true)));
    }

    private void uploadAvatarBytes(byte[] bytes, String mimeType, @Nullable String avatarEmojiDescriptor) {
        if (destroyed || exam == null || bytes == null || bytes.length == 0) return;
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                String nextUrl = data != null ? data.optString("avatarUrl", "") : "";
                String nextEmoji = data != null ? data.optString("avatarEmoji", avatarEmojiDescriptor != null ? avatarEmojiDescriptor : "")
                        : (avatarEmojiDescriptor != null ? avatarEmojiDescriptor : "");
                exam = exam.withAvatar(nextUrl, nextEmoji, -1);
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Exam photo updated.").show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to upload avatar.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject res = repo.uploadExamAvatarImage(token, exam.id, bytes, mimeType, avatarEmojiDescriptor);
            repo.postSuccess(cb, res);
        });
    }

    private void resetExamAvatar() {
        if (destroyed || exam == null) return;
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                exam = exam.withAvatar("", "", -1);
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.ic_delete, "Exam avatar reset.").show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to reset avatar.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject res = repo.deleteExamAvatar(token, exam.id);
            repo.postSuccess(cb, res);
        });
    }

    private static final class ExamAvatarHeaderView extends LinearLayout implements Theme.Colorable {

        private final Theme.ResourcesProvider resourcesProvider;
        private final AvatarDrawable avatarDrawable;
        private final BackupImageView avatarView;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final TextView actionHintView;

        ExamAvatarHeaderView(Context context, Theme.ResourcesProvider resourcesProvider, Runnable onEditClick) {
            super(context);
            this.resourcesProvider = resourcesProvider;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setPadding(dp(20), dp(18), dp(20), dp(16));

            avatarDrawable = new AvatarDrawable();
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(36));
            avatarView.setOnClickListener(v -> {
                if (onEditClick != null) onEditClick.run();
            });
            addView(avatarView, LayoutHelper.createLinear(72, 72, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 10));

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setGravity(Gravity.CENTER);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

            actionHintView = new TextView(context);
            actionHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            actionHintView.setTypeface(AndroidUtilities.bold());
            actionHintView.setGravity(Gravity.CENTER);
            actionHintView.setPadding(dp(12), dp(5), dp(12), dp(5));
            actionHintView.setText("Set Exam Photo or Emoji");
            actionHintView.setOnClickListener(v -> {
                if (onEditClick != null) onEditClick.run();
            });
            addView(actionHintView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            updateColors();
        }

        void bind(EveAdminModels.AdminExamItem exam) {
            if (exam == null) return;
            EveAdminUiChrome.bindExamAvatar(
                    avatarView, avatarDrawable, exam.id, exam.examName,
                    exam.avatarUrl, exam.avatarEmoji, exam.avatarColor, 72, resourcesProvider);
            EveAnimatedEmojiHelper.bindText(titleView, exam.examName);
            updateColors();
        }

        @Override
        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider);
            actionHintView.setTextColor(blue);
            actionHintView.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(blue, 0.12f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteBlueText);
        }
    }
}
