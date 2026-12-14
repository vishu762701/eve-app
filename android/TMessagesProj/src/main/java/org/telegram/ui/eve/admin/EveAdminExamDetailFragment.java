package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.NotificationsCheckCell;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamTestsFragment;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Clean Exam / Sub-Exam Management Workspace:
 * <ul>
 *     <li>Parent Container Exam (has >= 1 Sub-Exam): ultra-clean folder view (no tabs).</li>
 *     <li>Leaf Exam / Sub-Exam: 3 clean Telegram pill tabs ({@code Tests} | {@code Topics} | {@code Autopilot}).</li>
 * </ul>
 */
public class EveAdminExamDetailFragment extends BaseFragment {

    public static final int TAB_TESTS = 0;
    public static final int TAB_TOPICS = 1;
    public static final int TAB_AUTOPILOT = 2;

    private static final int INLINE_TEST_LIMIT = 8;
    private static final int INLINE_TOPIC_LIMIT = 8;

    private static final int REQ_PICK_SYLLABUS_PDF = 6402;
    private static final int MAX_SYLLABUS_BYTES = 18 * 1024 * 1024;
    private static final int MENU_MORE = 10;
    private static final int SUB_PREVIEW = 11;
    private static final int SUB_CLONE = 15;
    private static final int SUB_ADD_SUB_EXAM = 16;
    private static final int SUB_TOGGLE_PUBLISH = 12;
    private static final int SUB_ARCHIVE = 13;
    private static final int SUB_DELETE = 14;

    private static final int ID_EXAM_HEADER = 96;
    private static final int ID_ANIMATE_DP = 97;
    private static final int ID_PLAYBACK_MODE = 98;
    private static final int ID_RETRY_CATALOG = 99;
    private static final int ID_HEALTH_CARD = 111;
    private static final int ID_AUTO_PAUSED_BANNER = 112;
    private static final int ID_READINESS_CARD = 100;

    private static final int ID_MOCK_TESTS = 101;
    private static final int ID_QUESTION_BANK = 102;
    private static final int ID_SYLLABUS = 103;
    private static final int ID_EDIT_SYLLABUS_OUTLINE = 113;
    private static final int ID_INGEST_SYLLABUS_PDF = 114;
    private static final int ID_LEGACY_DIRECT_TESTS = 104;
    private static final int ID_TOPICS_HUB = 105;
    private static final int ID_QUESTION_FRESHNESS = 106;
    private static final int ID_FULL_MOCKS_ROW = 107;
    private static final int ID_TOPIC_TESTS_ROW = 108;
    private static final int ID_PENDING_REVIEW_ROW = 109;
    private static final int ID_AUTO_GEN_TOPICS = 110;
    private static final int ID_TOPIC_AUTOPILOT = 115;
    private static final int ID_FILL_MISSING_TOPICS = 116;
    private static final int ID_DIFFICULTY_CALIBRATION = 217;
    private static final int ID_EDIT_SETTINGS = 201;
    private static final int ID_LEADERBOARD_APPEARANCE = 213;
    private static final int ID_EXAM_INSIGHTS = 214;

    private static final int ID_AUTO_GEN_SWITCH = 208;
    private static final int ID_PICK_DAILY_TIME = 209;
    private static final int ID_AUTO_GEN_COUNT = 212;
    private static final int ID_EASY_BOOSTER_CYCLE = 216;
    private static final int ID_LAST_RUN_STATUS = 210;
    private static final int ID_VIEW_JOBS = 215;
    private static final int ID_GENERATE_TEST = 202;
    private static final int ID_GENERATE_TEST_NOW = 203;

    private static final int ID_ADD_SUB_EXAM = 350;
    private static final int ID_REORDER_SUB_EXAMS = 351;
    private static final int BASE_SUB_EXAM_ID = 1200;
    private static final int BASE_INLINE_TEST_ID = 2000;
    private static final int BASE_TOPIC_PREVIEW_ID = 3000;

    private SimpleActionBarMenuItem moreMenuItem;
    @Nullable private ActionBarMenuSubItem addSubExamMenuItem;
    @Nullable private ActionBarMenuSubItem togglePublishSubItem;
    @Nullable private ActionBarMenuSubItem archiveSubItem;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Runnable onExamMutated;
    private EveAdminModels.AdminExamItem exam;
    private List<EveAdminModels.AdminExamItem> allExams = Collections.emptyList();
    private List<EveAdminModels.AdminExamItem> childSubExams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> allTests = Collections.emptyList();
    private final List<EveAdminModels.AdminGeneratedTestItem> visibleInlineTests = new ArrayList<>();
    private List<EveAdminModels.ExamTopicItem> examTopics = Collections.emptyList();
    private final List<EveAdminModels.ExamTopicItem> visibleTopicPreviews = new ArrayList<>();
    @Nullable private EveAdminModels.QuestionFreshnessSummary freshnessSummary;
    @Nullable private EveAdminModels.ExamHealthSummary healthSummary;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EveAdminUiChrome.PinnedTabs pinnedTabs;
    private EveTelegramAvatarPicker avatarPicker;
    @Nullable private LinearLayout healthCardView;
    @Nullable private LinearLayout readinessCardView;
    private int activeTab = TAB_TESTS;
    private boolean avatarPickTargetsAllTests = false;
    private boolean subExamReorderMode = false;
    private boolean loadingCatalog = false;
    private boolean topicsLoadedOnce = false;
    private boolean topicsLoading = false;
    private boolean autoGenTopicsBusy = false;
    private boolean fillMissingBusy = false;
    private boolean ingestPdfBusy = false;
    private boolean freshnessRequested = false;
    private boolean healthRequested = false;
    private String catalogError = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reloadCatalog);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reloadCatalog);

    public static final class ReadinessStatus {
        public final boolean hasAvatar;
        public final boolean hasSyllabus;
        public final boolean hasTests;
        public final boolean hasPrompt;

        public ReadinessStatus(boolean hasAvatar, boolean hasSyllabus, boolean hasTests, boolean hasPrompt) {
            this.hasAvatar = hasAvatar;
            this.hasSyllabus = hasSyllabus;
            this.hasTests = hasTests;
            this.hasPrompt = hasPrompt;
        }

        public int completedCount() {
            return (hasAvatar ? 1 : 0) + (hasSyllabus ? 1 : 0) + (hasTests ? 1 : 0) + (hasPrompt ? 1 : 0);
        }

        public boolean isAllReady() {
            return completedCount() == 4;
        }
    }

    public static boolean isParentContainer(@Nullable List<EveAdminModels.AdminExamItem> subExams) {
        return subExams != null && !subExams.isEmpty();
    }

    @NonNull
    public static ReadinessStatus computeReadinessStatus(@NonNull EveAdminModels.AdminExamItem exam, int directTests) {
        boolean hasAvatar = exam.hasCustomAvatar();
        boolean hasSyllabus = !TextUtils.isEmpty(exam.syllabusFileName) || !TextUtils.isEmpty(exam.syllabusUrl);
        boolean hasTests = directTests > 0;
        boolean hasPrompt = !TextUtils.isEmpty(exam.aiPrompt) || !TextUtils.isEmpty(exam.generationPrompt);
        return new ReadinessStatus(hasAvatar, hasSyllabus, hasTests, hasPrompt);
    }

    @NonNull
    public static String formatNextRunCountdown(@Nullable String hhmmIst, long nowUtcMs) {
        int hour = 0;
        int min = 0;
        if (!TextUtils.isEmpty(hhmmIst)) {
            String[] parts = hhmmIst.trim().split(":");
            try {
                if (parts.length >= 1) hour = Math.max(0, Math.min(23, Integer.parseInt(parts[0].trim())));
                if (parts.length >= 2) min = Math.max(0, Math.min(59, Integer.parseInt(parts[1].trim())));
            } catch (Throwable ignored) {
            }
        }
        Calendar target = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata"), Locale.US);
        target.setTimeInMillis(nowUtcMs);
        target.set(Calendar.HOUR_OF_DAY, hour);
        target.set(Calendar.MINUTE, min);
        target.set(Calendar.SECOND, 0);
        target.set(Calendar.MILLISECOND, 0);
        if (target.getTimeInMillis() <= nowUtcMs) {
            target.add(Calendar.DAY_OF_YEAR, 1);
        }
        long diffMins = Math.max(1L, (target.getTimeInMillis() - nowUtcMs + 59_999L) / 60_000L);
        long h = diffMins / 60L;
        long m = diffMins % 60L;
        if (h <= 0L) {
            return String.format(Locale.US, "Next run in %dm", m);
        }
        return String.format(Locale.US, "Next run in %dh %dm", h, m);
    }

    @NonNull
    public static String formatDailyAutoGenSubtitle(@NonNull EveAdminModels.AdminExamItem exam, long nowUtcMs) {
        if (!exam.autoGenerationEnabled) {
            return "Off \u2022 Tap switch to enable";
        }
        String timeStr = !TextUtils.isEmpty(exam.autoGenTime) ? exam.autoGenTime.trim() : "00:00";
        String countdown = formatNextRunCountdown(timeStr, nowUtcMs);
        String shortCountdown = countdown.startsWith("Next run in ")
                ? ("Next in " + countdown.substring("Next run in ".length()))
                : countdown;
        return "Daily " + timeStr + " IST \u2022 " + formatAutoGenCountLabel(exam.autoGenCount) + " \u2022 " + shortCountdown;
    }

    @NonNull
    public static String buildSubExamSubtitle(@NonNull EveAdminModels.AdminExamItem sub) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %s",
                sub.timeLimitMinutes, sub.questionCount, formatNegativeMarkingRule(sub.negativeMarkingText)));
        boolean hasSyllabus = !TextUtils.isEmpty(sub.syllabusFileName) || !TextUtils.isEmpty(sub.syllabusUrl);
        sb.append(hasSyllabus ? " \u2022 Syllabus \u2713" : " \u2022 No Syllabus");
        if (sub.autoGenerationEnabled) {
            sb.append(" \u2022 Auto \u26A1");
        }
        return sb.toString();
    }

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

    @NonNull
    public static String buildAutopilotExamRulesSummary(@NonNull EveAdminModels.AdminExamItem exam) {
        String neg = TextUtils.isEmpty(exam.negativeMarkingText) || "0".equals(exam.negativeMarkingText)
                ? "No neg"
                : ("-" + exam.negativeMarkingText);
        String lang = "hindi".equalsIgnoreCase(exam.aiLanguage)
                ? "Hindi"
                : ("english".equalsIgnoreCase(exam.aiLanguage) ? "English" : "Bilingual");
        return String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %s \u2022 %s",
                exam.timeLimitMinutes, exam.questionCount, neg, lang);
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
    public boolean onBackPressed(boolean invoked) {
        if (subExamReorderMode) {
            if (invoked) {
                toggleSubExamReorderMode(false);
            }
            return false;
        }
        return super.onBackPressed(invoked);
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
        if (allExams.isEmpty()) {
            EveAdminRepository.ExamsCatalogData cachedCatalog = repo.getCachedExamsCatalog();
            if (cachedCatalog != null) {
                allExams = cachedCatalog.exams;
                if (allTests.isEmpty()) {
                    allTests = cachedCatalog.generatedTests;
                }
            }
        }
        if (exam != null) {
            List<EveAdminModels.ExamTopicItem> cachedTopics = repo.exams.getCachedExamTopics(exam.id);
            if (cachedTopics != null) {
                examTopics = cachedTopics;
                topicsLoadedOnce = true;
            }
        }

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
                    @Nullable String stickersetShortName,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickersetShortName, stickerId, backgroundColors, null);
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

        EveAdminUiChrome.Chrome setupChrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                exam != null ? exam.examName : "",
                exam != null ? buildSubtitle() : "",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (subExamReorderMode) {
                                toggleSubExamReorderMode(false);
                            } else {
                                finishFragment();
                            }
                        } else if (id == SUB_PREVIEW && exam != null) {
                            openStudentPreview();
                        } else if (id == SUB_CLONE && exam != null) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminExamDetailFragment.this,
                                    EveAdminExamEditorFragment.forCloneExam(exam, EveAdminExamDetailFragment.this::notifyParentAndReload));
                        } else if (id == SUB_ADD_SUB_EXAM && exam != null) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminExamDetailFragment.this,
                                    EveAdminExamEditorFragment.forCreateSubExam(exam, EveAdminExamDetailFragment.this::notifyParentAndReload));
                        } else if (id == SUB_TOGGLE_PUBLISH && exam != null) {
                            boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
                            updatePublishMode(canPublish ? "live" : "paused");
                        } else if (id == SUB_ARCHIVE && exam != null) {
                            updatePublishMode(exam.isArchived() ? "paused" : "archived");
                        } else if (id == SUB_DELETE && exam != null) {
                            confirmSafeDeleteExam();
                        }
                    }
                },
                () -> {
                    if (pinnedTabs != null) {
                        pinnedTabs.updateColors();
                    }
                }
        );
        chrome = setupChrome;
        listView = setupChrome.listView;
        listView.setReorderLongPressEnabled(true);
        listView.listenReorder(this::handleSubExamsReorder);
        pinnedTabs = EveAdminUiChrome.attachPinnedTabs(
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                new String[]{"Tests", "Topics", "Autopilot"},
                activeTab,
                page -> {
                    if (page != null && page >= TAB_TESTS && page <= TAB_AUTOPILOT && activeTab != page) {
                        activeTab = page;
                        if (activeTab == TAB_TOPICS && !topicsLoadedOnce && !topicsLoading) {
                            loadExamTopicsSilently();
                        } else if (activeTab == TAB_AUTOPILOT && !freshnessRequested) {
                            loadExamFreshnessSilently();
                        }
                        updateList();
                        if (listView != null) {
                            listView.scrollToPosition(0);
                        }
                    }
                }
        );
        healthCardView = new LinearLayout(context);
        healthCardView.setOrientation(LinearLayout.VERTICAL);
        healthCardView.setPadding(dp(16), dp(12), dp(16), dp(12));
        readinessCardView = new LinearLayout(context);
        readinessCardView.setOrientation(LinearLayout.VERTICAL);
        readinessCardView.setPadding(dp(16), dp(12), dp(16), dp(12));
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            moreMenuItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreMenuItem.setContentDescription("Exam Actions");
            moreMenuItem.addSubItem(SUB_PREVIEW, R.drawable.msg_openin, "Preview Student View");
            moreMenuItem.addSubItem(SUB_CLONE, R.drawable.msg_copy, "Clone Exam");
            addSubExamMenuItem = moreMenuItem.addSubItem(SUB_ADD_SUB_EXAM, R.drawable.msg_add, "Add Sub-Exam");
            togglePublishSubItem = moreMenuItem.addSubItem(SUB_TOGGLE_PUBLISH, R.drawable.msg_block, "Pause Exam");
            archiveSubItem = moreMenuItem.addSubItem(SUB_ARCHIVE, R.drawable.msg_archive, "Archive Exam");
            moreMenuItem.addColoredGap();
            ActionBarMenuSubItem deleteSubItem = moreMenuItem.addSubItem(SUB_DELETE, R.drawable.msg_delete, "Delete Exam");
            int dangerColor = Theme.getColor(Theme.key_text_RedBold, getResourceProvider());
            deleteSubItem.setColors(dangerColor, dangerColor);
            syncOverflowMenuItems();
        }

        syncParentOrLeafTabsChrome();
        fragmentView = setupChrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return setupChrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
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
        initialRefreshGate.cancel();
        autoSync.destroy();
        if (chrome != null && chrome.rootView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) chrome.rootView).destroyEmojiFields();
        }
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
        String status = exam.isArchived() ? "Archived" : (exam.isPaused() ? "Paused" : (exam.isDraft() ? "Draft" : "Live"));
        return String.format(Locale.US, "%s \u2022 %d min \u2022 %d Qs \u2022 %s",
                exam.category, exam.timeLimitMinutes, exam.questionCount, status);
    }

    private void reloadCatalog() {
        if (destroyed || exam == null) return;
        loadingCatalog = allExams.isEmpty() && allTests.isEmpty();
        catalogError = "";
        if (loadingCatalog) {
            updateList();
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed || data == null) return;
                loadingCatalog = false;
                catalogError = "";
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
                syncParentOrLeafTabsChrome();
                updateList();
                if (!isParentContainer(childSubExams)) {
                    if (!topicsLoadedOnce && !topicsLoading) {
                        loadExamTopicsSilently();
                    }
                    if (!healthRequested) {
                        loadExamHealthSilently();
                    }
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loadingCatalog = false;
                autoSync.markSynced();
                String err = message != null && !message.trim().isEmpty() ? message : "Unable to refresh exam details.";
                catalogError = err;
                EveErrorReporter.reportAsyncFailure("EveAdminExamDetailFragment", "reloadCatalog", err, httpStatus);
                BulletinFactory.of(EveAdminExamDetailFragment.this).createErrorBulletin(err).show();
                updateList();
            }
        });
    }

    private void notifyParentAndReload() {
        healthRequested = false;
        repo.invalidateCache();
        reloadCatalog();
        if (onExamMutated != null) {
            onExamMutated.run();
        }
    }

    private void syncParentOrLeafTabsChrome() {
        childSubExams = computeChildSubExams();
        boolean parentContainer = isParentContainer(childSubExams);
        if (pinnedTabs != null) {
            pinnedTabs.tabsContainer.setVisibility(parentContainer ? View.GONE : View.VISIBLE);
        }
        if (chrome != null) {
            chrome.setExtraTopInsetPx(parentContainer ? 0 : dp(EveAdminUiChrome.TABS_BAR_HEIGHT_DP));
        }
        syncOverflowMenuItems();
    }

    private void loadExamTopicsSilently() {
        if (destroyed || exam == null || topicsLoading) return;
        topicsLoading = true;
        EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.ExamTopicItem> data) {
                        if (destroyed) return;
                        topicsLoading = false;
                        topicsLoadedOnce = true;
                        examTopics = data != null ? data : Collections.emptyList();
                        if (!isParentContainer(childSubExams) && activeTab == TAB_TOPICS) {
                            updateList();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        topicsLoading = false;
                        if (!isParentContainer(childSubExams) && activeTab == TAB_TOPICS) {
                            updateList();
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.exams.fetchExamTopics(token, exam.id)));
    }

    private void loadExamFreshnessSilently() {
        if (destroyed || exam == null || freshnessRequested) return;
        freshnessRequested = true;
        EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary>() {
                    @Override
                    public void onSuccess(EveAdminModels.QuestionFreshnessSummary data) {
                        if (destroyed || data == null) return;
                        freshnessSummary = data;
                        if (!isParentContainer(childSubExams) && activeTab == TAB_AUTOPILOT) {
                            updateList();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        // Silent background preview; tapping Question Freshness handles full state.
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.exams.fetchExamFreshness(token, exam.id)));
    }

    private void loadExamHealthSilently() {
        if (destroyed || exam == null || healthRequested) return;
        healthRequested = true;
        EveAdminRepository.ResultCallback<EveAdminModels.ExamHealthSummary> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.ExamHealthSummary>() {
                    @Override
                    public void onSuccess(EveAdminModels.ExamHealthSummary data) {
                        if (destroyed || data == null) return;
                        healthSummary = data;
                        if (!isParentContainer(childSubExams) && activeTab == TAB_TESTS) {
                            updateList();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        // Silent background preview; exam fields provide immediate fallback.
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchExamHealth(token, exam.id)));
    }

    @NonNull
    public static String formatHealthCardLine(
            @NonNull EveAdminModels.AdminExamItem exam,
            @Nullable EveAdminModels.ExamHealthSummary health,
            long nowUtcMs) {
        int bank = health != null ? health.bankSize : Math.max(0, exam.bankQuestionCount);
        int covered = health != null ? health.coveredTopics : 0;
        int totalTopics = health != null ? health.totalTopics : Math.max(0, exam.topicCount);
        String weak = health != null && !TextUtils.isEmpty(health.weakestTopicTitle)
                ? (health.weakestTopicTitle + " (" + Math.round(health.weakestTopicAvgPct) + "%)")
                : "\u2014";
        String nextRun;
        if (exam.autoGenerationEnabled) {
            String countdown = formatNextRunCountdown(exam.autoGenTime, nowUtcMs);
            nextRun = countdown.startsWith("Next run in ")
                    ? countdown.substring("Next run in ".length())
                    : countdown;
        } else {
            nextRun = "Off";
        }
        return String.format(Locale.US,
                "Bank: %d Qs \u2022 Topics: %d/%d \u2022 Weakest: %s \u2022 Next Run: %s",
                bank, covered, totalTopics, weak, nextRun);
    }

    @NonNull
    public static String formatTopicAutopilotSummary(@NonNull EveAdminModels.AdminExamItem exam) {
        return (exam.topicAutoGenEnabled ? "ON" : "OFF")
                + " \u2022 " + exam.topicQuestionsPerTest + " Qs"
                + " \u2022 " + exam.topicTargetSetsPerTopic + " sets/topic"
                + " \u2022 " + exam.topicDailyCount + "/day";
    }

    private void autoGenerateTopicsNow() {
        if (destroyed || exam == null || autoGenTopicsBusy) return;
        autoGenTopicsBusy = true;
        updateList();
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Generating syllabus topics...").show();
        EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.ExamTopicItem> data) {
                        if (destroyed) return;
                        autoGenTopicsBusy = false;
                        topicsLoadedOnce = true;
                        examTopics = data != null ? data : Collections.emptyList();
                        updateList();
                        BulletinFactory.of(EveAdminExamDetailFragment.this)
                                .createSimpleBulletin(R.raw.contact_check,
                                        "Generated " + examTopics.size() + " syllabus topics").show();
                        if (onExamMutated != null) {
                            onExamMutated.run();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        autoGenTopicsBusy = false;
                        updateList();
                        BulletinFactory.of(EveAdminExamDetailFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to auto-generate topics.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.exams.autoGenerateExamTopics(token, exam.id)));
    }

    private void updateList() {
        syncParentOrLeafTabsChrome();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (exam == null && !catalogError.isEmpty()) {
                chrome.showErrorState("Couldn't Load Exam", catalogError, this::reloadCatalog);
            } else {
                chrome.hideEmptyState();
            }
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

    private void bindReadinessCard(@NonNull EveAdminModels.AdminExamItem targetExam, int directTests) {
        if (readinessCardView == null || getParentActivity() == null) {
            return;
        }
        Context context = readinessCardView.getContext();
        Theme.ResourcesProvider rp = getResourceProvider();
        ReadinessStatus status = computeReadinessStatus(targetExam, directTests);
        readinessCardView.removeAllViews();

        LinearLayout headerRow = new LinearLayout(context);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(context);
        titleTv.setText("Exam Readiness");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        headerRow.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView countTv = new TextView(context);
        countTv.setText(status.completedCount() + "/4 ready");
        countTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        countTv.setTypeface(AndroidUtilities.bold());
        countTv.setTextColor(Theme.getColor(
                status.isAllReady() ? Theme.key_windowBackgroundWhiteGreenText : Theme.key_color_orange, rp));
        headerRow.addView(countTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        readinessCardView.addView(headerRow, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout pillsRow = new LinearLayout(context);
        pillsRow.setOrientation(LinearLayout.HORIZONTAL);

        final String[] labels = new String[] { "Avatar", "Syllabus", "Tests", "Prompt" };
        final boolean[] readyFlags = new boolean[] {
                status.hasAvatar, status.hasSyllabus, status.hasTests, status.hasPrompt
        };
        final Runnable[] actions = new Runnable[] {
                this::showAvatarPickerDialog,
                () -> {
                    if (status.hasSyllabus) showSyllabusActions();
                    else launchSyllabusPdfPicker();
                },
                () -> {
                    if (status.hasTests) EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(exam));
                    else EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPromptFragment(exam, allExams, this::notifyParentAndReload));
                },
                () -> EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPromptFragment(exam, allExams, this::notifyParentAndReload))
        };
        int okColor = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        int todoColor = Theme.getColor(Theme.key_color_orange, rp);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean done = readyFlags[i];
            TextView pill = new TextView(context);
            pill.setText((done ? "\u2713 " : "\u25CB ") + labels[i]);
            pill.setSingleLine(true);
            pill.setMaxLines(1);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            pill.setTypeface(AndroidUtilities.bold());
            pill.setPadding(dp(11), dp(7), dp(11), dp(7));
            int fg = done ? okColor : todoColor;
            pill.setTextColor(fg);
            pill.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(fg, 0.14f)));
            pill.setOnClickListener(v -> actions[idx].run());
            pillsRow.addView(pill, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, i == labels.length - 1 ? 0 : 7, 0));
        }
        scroll.addView(pillsRow);
        readinessCardView.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        if (exam == null) {
            return;
        }

        childSubExams = computeChildSubExams();
        boolean parentContainer = isParentContainer(childSubExams);
        if (!parentContainer && subExamReorderMode) {
            subExamReorderMode = false;
            if (listView != null) {
                listView.allowReorder(false);
            }
        }
        ExamTestCountSummary testSummary = computeExamTestSummary(exam.id, childSubExams, allTests);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec examAnimSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(exam.avatarEmoji);

        if (parentContainer) {
            // Parent Container Exam: ultra-clean folder view (no tabs, zero clutter)
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    ID_EXAM_HEADER,
                    exam,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            exam.id,
                            exam.examName,
                            buildExamSettingsSummary(exam),
                            exam.avatarUrl,
                            exam.avatarEmoji,
                            exam.avatarColor,
                            "Set Photo / Emoji",
                            EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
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

            items.add(UItem.asHeader("Sub-Exams (" + childSubExams.size() + ")"));
            if (!catalogError.isEmpty() && allExams.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_RETRY_CATALOG,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_retry,
                        "Retry Loading Sub-Exams & Counts",
                        catalogError,
                        "Retry"));
            }
            if (subExamReorderMode && adapter != null) {
                adapter.reorderSectionStart();
            }
            for (int i = 0; i < childSubExams.size(); i++) {
                EveAdminModels.AdminExamItem sub = childSubExams.get(i);
                int subTests = countTestsForExamId(sub.id);
                String countLabel = subTests + (subTests == 1 ? " test" : " tests");
                String statusBadge = sub.isArchived()
                        ? "Archived"
                        : (sub.isPaused()
                                ? "Paused"
                                : (sub.autoGenerationEnabled ? (countLabel + " \u2022 Auto") : countLabel));
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        BASE_SUB_EXAM_ID + i,
                        sub,
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                sub.id,
                                sub.examName,
                                buildSubExamSubtitle(sub),
                                sub.avatarUrl,
                                sub.avatarEmoji,
                                sub.avatarColor,
                                statusBadge,
                                sub.isPaused() ? EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
            }
            if (subExamReorderMode && adapter != null) {
                adapter.reorderSectionEnd();
            }
            if (childSubExams.size() > 1) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_REORDER_SUB_EXAMS,
                        subExamReorderMode ? IconBackgroundColors.BLUE.top : IconBackgroundColors.GRAY.top,
                        subExamReorderMode ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.GRAY.bottom,
                        subExamReorderMode ? R.drawable.ic_ab_done : R.drawable.msg_list,
                        subExamReorderMode ? "Done Reordering Sub-Exams" : "Reorder Sub-Exams",
                        subExamReorderMode ? "Hold & drag sub-exams above to change order" : "Arrange display order of sub-exams",
                        subExamReorderMode ? "Done" : "Drag"));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_ADD_SUB_EXAM,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_add,
                    "Add Sub-Exam",
                    "Create a sub-exam under this exam",
                    null));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Folder Controls"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EDIT_SETTINGS,
                    IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.msg_settings,
                    "Exam Settings",
                    buildExamSettingsSummary(exam),
                    "Edit"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SYLLABUS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_folders,
                    "Common Syllabus PDF",
                    buildSyllabusSummary(),
                    null));
            boolean hasLbOverride = exam.leaderboardTheme != null && exam.leaderboardTheme.hasCustomIcons();
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_LEADERBOARD_APPEARANCE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_palette,
                    "Leaderboard Appearance",
                    hasLbOverride ? "Custom podium icons active for this exam" : "Inheriting global leaderboard appearance",
                    hasLbOverride ? "Custom" : "Global"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXAM_INSIGHTS,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_stats,
                    "Exam Insights",
                    "Attempts, scores & weak topics across sub-exams",
                    null));
            if (testSummary.directTests > 0) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_LEGACY_DIRECT_TESTS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_list,
                        "Legacy Direct Tests (" + testSummary.directTests + ")",
                        "Existing direct tests on this parent container",
                        "Legacy"));
            }
            items.add(UItem.asShadow(null));
            return;
        }

        // Leaf Exam / Sub-Exam: 3 Clean Telegram Pill Tabs (Tests | Topics | Autopilot)
        items.add(UItem.asSpace(dp(EveAdminUiChrome.TABS_BAR_HEIGHT_DP)));
        if (!catalogError.isEmpty() && allExams.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY_CATALOG,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Exam Data",
                    catalogError,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (activeTab == TAB_TESTS) {
            fillLeafTestsTab(items, testSummary);
        } else if (activeTab == TAB_TOPICS) {
            fillLeafTopicsTab(items);
        } else {
            fillLeafAutopilotTab(items, examAnimSpec);
        }
    }

    private void bindHealthCard(@NonNull EveAdminModels.AdminExamItem targetExam) {
        if (healthCardView == null || getParentActivity() == null) {
            return;
        }
        Context context = healthCardView.getContext();
        Theme.ResourcesProvider rp = getResourceProvider();
        healthCardView.removeAllViews();

        LinearLayout headerRow = new LinearLayout(context);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(context);
        titleTv.setText("Exam Health");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        headerRow.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        int covPct = healthSummary != null ? healthSummary.topicCoveragePct : 0;
        TextView badgeTv = new TextView(context);
        badgeTv.setText(covPct + "% topics covered");
        badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        badgeTv.setTypeface(AndroidUtilities.bold());
        int okColor = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        int warnColor = Theme.getColor(Theme.key_color_orange, rp);
        badgeTv.setTextColor(covPct >= 75 ? okColor : warnColor);
        headerRow.addView(badgeTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        healthCardView.addView(headerRow, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        TextView summaryTv = new TextView(context);
        summaryTv.setText(formatHealthCardLine(targetExam, healthSummary, System.currentTimeMillis()));
        summaryTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        summaryTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        summaryTv.setLineSpacing(dp(2), 1f);
        healthCardView.addView(summaryTv, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void fillLeafTestsTab(ArrayList<UItem> items, ExamTestCountSummary testSummary) {
        boolean anyAutoPaused = (healthSummary != null && (healthSummary.autoPaused || healthSummary.topicAutoPaused))
                || exam.isFullAutoPaused()
                || exam.isTopicAutoPaused();
        if (anyAutoPaused) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_AUTO_PAUSED_BANNER,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_warning,
                    "Auto-paused after 3 failures \u2014 tap to resume",
                    !TextUtils.isEmpty(exam.lastGenerationError) ? exam.lastGenerationError : "Schedule paused for safety",
                    "Resume"));
            items.add(UItem.asShadow(null));
        }

        if (healthCardView != null) {
            bindHealthCard(exam);
            items.add(UItem.asCustom(ID_HEALTH_CARD, healthCardView));
            items.add(UItem.asShadow(null));
        }

        ReadinessStatus readiness = computeReadinessStatus(exam, testSummary.directTests);
        if (!readiness.isAllReady() && readinessCardView != null) {
            bindReadinessCard(exam, testSummary.directTests);
            items.add(UItem.asCustom(ID_READINESS_CARD, readinessCardView));
            items.add(UItem.asShadow(null));
        }

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_GENERATE_TEST_NOW,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_bot,
                "+ Generate Test Now",
                "Instant AI mock test or custom prompt run",
                "Generate"));
        items.add(UItem.asShadow(null));

        visibleInlineTests.clear();
        int fullMockCount = 0;
        int topicWiseCount = 0;
        int pendingCount = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t == null || !exam.id.equals(t.examId)) continue;
            visibleInlineTests.add(t);
            if (t.isTopicWise()) topicWiseCount++;
            else fullMockCount++;
            if (EveAdminGeneratedTestsReviewFragment.classifyReviewTab(t)
                    == EveAdminGeneratedTestsReviewFragment.TAB_PENDING) {
                pendingCount++;
            }
        }
        Collections.sort(visibleInlineTests, (a, b) -> Long.compare(b.generatedAtMs, a.generatedAtMs));

        items.add(UItem.asHeader("Tests & Question Bank"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FULL_MOCKS_ROW,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_list,
                "Full Mocks",
                fullMockCount > 0 ? "View & manage full-length mock tests" : "No full mocks generated yet",
                String.valueOf(fullMockCount)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOPIC_TESTS_ROW,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_folders,
                "Topic-Wise Tests",
                topicWiseCount > 0 ? "View & manage syllabus topic tests" : "No topic-wise tests yet",
                String.valueOf(topicWiseCount)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PENDING_REVIEW_ROW,
                pendingCount > 0 ? IconBackgroundColors.ORANGE.top : IconBackgroundColors.GREEN.top,
                pendingCount > 0 ? IconBackgroundColors.ORANGE.bottom : IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_recent,
                "Pending Review",
                pendingCount > 0
                        ? (pendingCount + (pendingCount == 1 ? " test awaiting approval" : " tests awaiting approval"))
                        : "All generated tests reviewed",
                String.valueOf(pendingCount)));
        String qBankTitle = exam.bankQuestionCount >= 0
                ? ("Question Bank (" + exam.bankQuestionCount + ")")
                : "Question Bank";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_QUESTION_BANK,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_view_file,
                qBankTitle,
                "Add, edit & bulk import questions",
                exam.bankQuestionCount >= 0 ? String.valueOf(exam.bankQuestionCount) : null));
        items.add(UItem.asShadow(null));

        if (!visibleInlineTests.isEmpty()) {
            items.add(UItem.asHeader("Recent Tests (" + visibleInlineTests.size() + ")"));
            int cap = Math.min(INLINE_TEST_LIMIT, visibleInlineTests.size());
            for (int i = 0; i < cap; i++) {
                EveAdminModels.AdminGeneratedTestItem t = visibleInlineTests.get(i);
                String kindLabel = t.isTopicWise()
                        ? (!t.topicTitle.isEmpty() ? ("Topic: " + t.topicTitle) : "Topic-Wise")
                        : "Full Mock";
                String sub = kindLabel + " \u2022 " + t.questionCount + " Qs";
                String badge = t.isLive() ? "Live" : (t.isRejected() ? "Rejected" : "Pending");
                int badgeStyle = t.isLive()
                        ? EveAdminUiChrome.AvatarRowCell.BADGE_GREEN
                        : (t.isRejected()
                                ? EveAdminUiChrome.AvatarRowCell.BADGE_RED
                                : EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE);
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        BASE_INLINE_TEST_ID + i,
                        t,
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                t.id,
                                t.title,
                                sub,
                                t.avatarUrl,
                                t.avatarEmoji,
                                t.avatarColor,
                                badge,
                                badgeStyle)));
            }
            if (visibleInlineTests.size() > INLINE_TEST_LIMIT) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOCK_TESTS,
                        IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                        R.drawable.msg_list,
                        "View All Tests (" + visibleInlineTests.size() + ")",
                        "Open full mock tests manager",
                        "All"));
            }
            items.add(UItem.asShadow(null));
        } else if (loadingCatalog) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else {
            items.add(UItem.asShadow("No tests generated yet. Tap + Generate Test Now above."));
        }
    }

    private void fillLeafTopicsTab(ArrayList<UItem> items) {
        items.add(UItem.asHeader("Syllabus & Outline"));
        boolean hasPdf = !TextUtils.isEmpty(exam.syllabusFileName) || !TextUtils.isEmpty(exam.syllabusUrl);
        boolean hasOutline = !TextUtils.isEmpty(exam.syllabusOutline);
        String syllabusSub;
        String syllabusBadge;
        if (hasPdf) {
            syllabusSub = buildSyllabusSummary();
            syllabusBadge = "PDF \u2713";
        } else if (hasOutline) {
            String outline = exam.syllabusOutline.trim();
            syllabusSub = "AI Outline: " + (outline.length() > 90 ? outline.substring(0, 87) + "..." : outline);
            syllabusBadge = "Outline";
        } else {
            syllabusSub = "No syllabus PDF attached \u2014 tap to upload";
            syllabusBadge = "Upload";
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SYLLABUS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_folders,
                "Syllabus PDF",
                syllabusSub,
                syllabusBadge));
        String outlineSnippet = hasOutline
                ? (exam.syllabusOutline.trim().length() > 90
                        ? exam.syllabusOutline.trim().substring(0, 87) + "..."
                        : exam.syllabusOutline.trim())
                : "Review or paste structured syllabus text for AI & Topic extraction";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EDIT_SYLLABUS_OUTLINE,
                IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                R.drawable.msg_edit,
                "Edit Syllabus Outline",
                outlineSnippet,
                hasOutline ? (exam.syllabusOutline.trim().length() + " ch") : "Edit"));
        if (hasPdf) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_INGEST_SYLLABUS_PDF,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_view_file,
                    ingestPdfBusy ? "Ingesting PDF Text..." : "Ingest PDF Text",
                    "Extract readable syllabus text into editable outline",
                    ingestPdfBusy ? "Wait" : "Extract"));
        }
        items.add(UItem.asShadow(null));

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
            topicsSub = "No topics yet \u2014 tap Auto-Generate Topics below";
        } else {
            topicsSub = activeTopicCount + " active \u2022 " + coveredCount + " covered \u2022 " + missingCount + " missing";
        }

        items.add(UItem.asHeader("Topic Autopilot"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOPIC_AUTOPILOT,
                exam.topicAutoGenEnabled ? IconBackgroundColors.GREEN.top : IconBackgroundColors.GRAY.top,
                exam.topicAutoGenEnabled ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.GRAY.bottom,
                R.drawable.msg_bot,
                "Topic Autopilot",
                formatTopicAutopilotSummary(exam),
                exam.topicAutoGenEnabled ? "ON" : "OFF"));
        if (missingCount > 0) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_FILL_MISSING_TOPICS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_add,
                    fillMissingBusy ? "Filling Missing Topics..." : "Fill Missing Topics (" + missingCount + ")",
                    "Generate Part 1 (up to 3 uncovered topics per tap)",
                    fillMissingBusy ? "Wait" : "Fill"));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Topics & Topic-Wise Tests"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOPICS_HUB,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_folders,
                "Manage Topics & Topic-Wise Tests",
                topicsSub,
                examTopics.isEmpty() ? "Open" : String.valueOf(activeTopicCount)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_AUTO_GEN_TOPICS,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_bot,
                autoGenTopicsBusy ? "Auto-Generating Topics..." : "Auto-Generate Topics",
                "Extract structured topics from syllabus using AI",
                autoGenTopicsBusy ? "Wait" : "AI"));

        visibleTopicPreviews.clear();
        if (!examTopics.isEmpty()) {
            int cap = Math.min(INLINE_TOPIC_LIMIT, examTopics.size());
            for (int i = 0; i < cap; i++) {
                EveAdminModels.ExamTopicItem topic = examTopics.get(i);
                visibleTopicPreviews.add(topic);
                boolean covered = topic.testCount > 0 || coveredTopicIds.contains(topic.id);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_TOPIC_PREVIEW_ID + i,
                        covered ? IconBackgroundColors.GREEN.top : IconBackgroundColors.ORANGE.top,
                        covered ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_list,
                        topic.title,
                        EveAdminExamTopicsFragment.formatTopicSubtitle(topic),
                        covered ? "Covered" : "Missing"));
            }
        }
        items.add(UItem.asShadow(null));
    }

    private void fillLeafAutopilotTab(
            ArrayList<UItem> items,
            @Nullable EveAnimatedEmojiHelper.AnimatedAvatarSpec examAnimSpec) {
        // Card 1: Master Prompt & Quality
        items.add(UItem.asHeader("Master Prompt & Quality"));
        boolean hasPrompt = !TextUtils.isEmpty(exam.aiPrompt);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_GENERATE_TEST,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_bot,
                "AI Prompt Studio",
                hasPrompt ? "Custom prompt set" : "Prompt empty \u2014 tap to write",
                hasPrompt ? "Set" : "Empty"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_DIFFICULTY_CALIBRATION,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_settings,
                "Difficulty Calibration",
                "adaptive".equalsIgnoreCase(exam.aiDifficulty)
                        ? "Auto-adjusts from recent student scores"
                        : "Base difficulty for AI mock generation",
                formatDifficultyDisplayLabel(exam.aiDifficulty)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EASY_BOOSTER_CYCLE,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_retry,
                "Easy Booster Cycle",
                formatNextTestDifficultyPreview(exam),
                formatEasyBoosterCycleLabel(exam.easyEveryNTests)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_QUESTION_FRESHNESS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_stats,
                "Question Freshness",
                freshnessSummary != null
                        ? EveAdminQuestionFreshnessFragment.formatFreshnessHeadline(freshnessSummary)
                        : "Uniqueness % & near-duplicate scanner",
                freshnessSummary != null && freshnessSummary.totalQuestions > 0
                        ? (Math.round(freshnessSummary.uniquenessPct) + "%")
                        : "Scan"));
        items.add(UItem.asShadow(null));

        // Card 2: Daily Schedule
        long nowMs = System.currentTimeMillis();
        items.add(UItem.asHeader("Daily Schedule"));
        items.add(UItem.asButtonCheck(
                ID_AUTO_GEN_SWITCH,
                "Daily Auto-Generation",
                formatDailyAutoGenSubtitle(exam, nowMs))
                .setChecked(exam.autoGenerationEnabled));
        if (exam.autoGenerationEnabled) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PICK_DAILY_TIME,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_calendar2,
                    "Next Daily Run Time",
                    formatNextRunCountdown(exam.autoGenTime, nowMs),
                    exam.autoGenTime + " IST"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_AUTO_GEN_COUNT,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_list,
                    "Tests per Run",
                    "Back-to-back daily tests",
                    formatAutoGenCountLabel(exam.autoGenCount)));
        }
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
                ID_VIEW_JOBS,
                IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                R.drawable.msg_recent,
                "View Generation Jobs",
                "Inspect & retry recent generation jobs",
                null));
        items.add(UItem.asShadow(null));

        // Card 3: Exam Rules & Insights
        items.add(UItem.asHeader("Exam Rules & Insights"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EDIT_SETTINGS,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.msg_settings,
                "Exam Settings",
                buildAutopilotExamRulesSummary(exam),
                "Edit"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EXAM_INSIGHTS,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_stats,
                "Exam Insights",
                "Attempts, weak topics & question quality",
                null));
        items.add(UItem.asShadow(null));

        // Card 4: Appearance
        items.add(UItem.asHeader("Appearance"));
        items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                ID_EXAM_HEADER,
                exam,
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        exam.id,
                        exam.examName,
                        buildExamSettingsSummary(exam),
                        exam.avatarUrl,
                        exam.avatarEmoji,
                        exam.avatarColor,
                        "Set Photo / Emoji",
                        EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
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
        boolean hasLbOverride = exam.leaderboardTheme != null && exam.leaderboardTheme.hasCustomIcons();
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LEADERBOARD_APPEARANCE,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_palette,
                "Leaderboard Appearance",
                hasLbOverride ? "Custom podium icons active for this exam" : "Inheriting global leaderboard appearance",
                hasLbOverride ? "Custom" : "Global"));
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || exam == null) {
            return;
        }
        switch (item.id) {
            case ID_RETRY_CATALOG:
                reloadCatalog();
                break;
            case ID_EXAM_HEADER:
                showAvatarPickerDialog();
                break;
            case ID_ANIMATE_DP: {
                EveAdminDialogUi.handleAnimateDpSplitRowClick(
                        this, exam.avatarEmoji, view, x, this::saveExamAvatarPlayback);
                break;
            }
            case ID_PLAYBACK_MODE:
                EveAdminDialogUi.showAvatarPlaybackPickerDialog(this, exam.avatarEmoji, this::saveExamAvatarPlayback);
                break;
            case ID_MOCK_TESTS:
            case ID_LEGACY_DIRECT_TESTS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(exam));
                break;
            case ID_FULL_MOCKS_ROW:
                EveAdminUiChrome.safePresentFragment(
                        this, new EveAdminGeneratedTestsFragment(exam, EveAdminGeneratedTestsFragment.KIND_FULL));
                break;
            case ID_TOPIC_TESTS_ROW:
                EveAdminUiChrome.safePresentFragment(
                        this, new EveAdminGeneratedTestsFragment(exam, EveAdminGeneratedTestsFragment.KIND_TOPIC));
                break;
            case ID_PENDING_REVIEW_ROW:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
                break;
            case ID_QUESTION_BANK:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionsFragment(exam));
                break;
            case ID_TOPICS_HUB:
                EveAdminUiChrome.safePresentFragment(
                        this, new EveAdminExamTopicsFragment(exam, allTests, this::notifyParentAndReload));
                break;
            case ID_AUTO_GEN_TOPICS:
                autoGenerateTopicsNow();
                break;
            case ID_TOPIC_AUTOPILOT:
                showTopicAutopilotBottomSheet();
                break;
            case ID_FILL_MISSING_TOPICS:
                fillMissingTopicsNow();
                break;
            case ID_AUTO_PAUSED_BANNER:
                resumeAutoPausedSchedules();
                break;
            case ID_EDIT_SYLLABUS_OUTLINE:
                showEditSyllabusOutlineDialog();
                break;
            case ID_INGEST_SYLLABUS_PDF:
                ingestSyllabusPdfNow();
                break;
            case ID_DIFFICULTY_CALIBRATION:
                openExamDifficultyPicker();
                break;
            case ID_QUESTION_FRESHNESS:
                EveAdminUiChrome.safePresentFragment(
                        this, new EveAdminQuestionFreshnessFragment(exam));
                break;
            case ID_EASY_BOOSTER_CYCLE:
                openEasyBoosterCyclePicker();
                break;
            case ID_SYLLABUS:
                showSyllabusActions();
                break;
            case ID_EDIT_SETTINGS:
                EveAdminUiChrome.safePresentFragment(
                        this, EveAdminExamEditorFragment.forEditExam(exam, this::notifyParentAndReload));
                break;
            case ID_EXAM_INSIGHTS:
                EveAdminUiChrome.safePresentFragment(
                        this,
                        new EveAdminExamAnalyticsFragment(isParentContainer(childSubExams) ? null : exam));
                break;
            case ID_AUTO_GEN_SWITCH:
                if (EveAdminDialogUi.isNotificationsSwitchTap(view, x)) {
                    saveAutoGenSchedule(!exam.autoGenerationEnabled, exam.autoGenTime);
                } else if (exam.autoGenerationEnabled) {
                    openDailyTimePicker();
                } else {
                    EveAdminDialogUi.showInfo(this, "Tap the switch on the right to enable Daily Auto-Generation.");
                }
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
            case ID_VIEW_JOBS:
                openExamGenerationJobs();
                break;
            case ID_GENERATE_TEST:
            case ID_GENERATE_TEST_NOW:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPromptFragment(exam, allExams, this::notifyParentAndReload));
                break;
            case ID_LEADERBOARD_APPEARANCE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminLeaderboardThemeFragment(exam, this::notifyParentAndReload));
                break;
            case ID_REORDER_SUB_EXAMS:
                toggleSubExamReorderMode(!subExamReorderMode);
                break;
            case ID_ADD_SUB_EXAM:
                EveAdminUiChrome.safePresentFragment(
                        this, EveAdminExamEditorFragment.forCreateSubExam(exam, this::notifyParentAndReload));
                break;
            default:
                if (item.id >= BASE_TOPIC_PREVIEW_ID) {
                    int tIdx = item.id - BASE_TOPIC_PREVIEW_ID;
                    if (tIdx >= 0 && tIdx < visibleTopicPreviews.size()) {
                        EveAdminUiChrome.safePresentFragment(
                                this, new EveAdminExamTopicsFragment(exam, allTests, this::notifyParentAndReload));
                    }
                } else if (item.id >= BASE_INLINE_TEST_ID && item.id < BASE_TOPIC_PREVIEW_ID) {
                    int testIdx = item.id - BASE_INLINE_TEST_ID;
                    if (testIdx >= 0 && testIdx < visibleInlineTests.size()) {
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestDetailFragment(
                                visibleInlineTests.get(testIdx), exam, this::notifyParentAndReload));
                    }
                } else if (!subExamReorderMode && item.id >= BASE_SUB_EXAM_ID && item.id < BASE_INLINE_TEST_ID) {
                    int idx = item.id - BASE_SUB_EXAM_ID;
                    if (idx >= 0 && idx < childSubExams.size()) {
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(
                                childSubExams.get(idx), allTests, this::notifyParentAndReload));
                    }
                }
                break;
        }
    }

    private void toggleSubExamReorderMode(boolean enable) {
        if (enable && childSubExams.size() < 2) {
            return;
        }
        subExamReorderMode = enable;
        if (listView != null) {
            listView.allowReorder(subExamReorderMode);
        }
        updateList();
    }

    private void handleSubExamsReorder(int sectionId, ArrayList<UItem> reorderedItems) {
        if (destroyed || !subExamReorderMode || reorderedItems == null || reorderedItems.size() < 2) {
            return;
        }
        final List<EveAdminModels.AdminExamItem> prevAll = new ArrayList<>(allExams);
        final List<EveAdminModels.AdminExamItem> prevSubs = new ArrayList<>(childSubExams);
        List<EveAdminModels.AdminExamItem> nextSubs = new ArrayList<>(reorderedItems.size());
        List<String> orderedIds = new ArrayList<>(reorderedItems.size());
        for (UItem u : reorderedItems) {
            if (u != null && u.object instanceof EveAdminModels.AdminExamItem) {
                EveAdminModels.AdminExamItem sub = (EveAdminModels.AdminExamItem) u.object;
                nextSubs.add(sub);
                orderedIds.add(sub.id);
            }
        }
        if (orderedIds.isEmpty()) return;

        List<EveAdminModels.AdminExamItem> mergedAll = new ArrayList<>(allExams.size());
        int nextSubPtr = 0;
        HashSet<String> reorderedSet = new HashSet<>(orderedIds);
        for (EveAdminModels.AdminExamItem item : allExams) {
            if (item != null && reorderedSet.contains(item.id)) {
                mergedAll.add(nextSubs.get(nextSubPtr++));
            } else {
                mergedAll.add(item);
            }
        }
        allExams = mergedAll;
        childSubExams = nextSubs;

        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Sub-exam order saved").show();
                if (onExamMutated != null) {
                    onExamMutated.run();
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                allExams = prevAll;
                childSubExams = prevSubs;
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Could not save sub-exam order.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.reorderExams(token, orderedIds);
            repo.postSuccess(cb, null);
        });
    }

    private void openExamGenerationJobs() {
        if (destroyed || exam == null) return;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Loading generation jobs...").show();
        EveAdminRepository.ResultCallback<List<EveAdminModels.GenerationJobItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.GenerationJobItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.GenerationJobItem> jobs) {
                        if (destroyed) return;
                        List<EveAdminModels.GenerationJobItem> filtered = new ArrayList<>();
                        if (jobs != null) {
                            for (EveAdminModels.GenerationJobItem j : jobs) {
                                if (j != null && exam.id.equals(j.examId)) {
                                    filtered.add(j);
                                }
                            }
                        }
                        List<EveAdminModels.GenerationJobItem> display = !filtered.isEmpty()
                                ? filtered
                                : (jobs != null ? jobs : Collections.emptyList());
                        EveAdminDialogUi.showGenerationJobsSheet(
                                EveAdminExamDetailFragment.this,
                                repo,
                                display,
                                EveAdminExamDetailFragment.this::notifyParentAndReload);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminExamDetailFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Could not load generation jobs.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchFailedJobs(token)));
    }

    private void syncOverflowMenuItems() {
        if (moreMenuItem == null) {
            return;
        }
        if (exam == null) {
            moreMenuItem.setVisibility(View.GONE);
            return;
        }
        moreMenuItem.setVisibility(View.VISIBLE);
        if (addSubExamMenuItem != null) {
            boolean showAddSubInMenu = exam.parentExamId.trim().isEmpty() && childSubExams.isEmpty();
            addSubExamMenuItem.setVisibility(showAddSubInMenu ? View.VISIBLE : View.GONE);
        }
        boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
        if (togglePublishSubItem != null) {
            togglePublishSubItem.setTextAndIcon(
                    canPublish ? "Publish Live" : "Pause Exam",
                    canPublish ? R.drawable.msg_select : R.drawable.msg_block
            );
        }
        if (archiveSubItem != null) {
            archiveSubItem.setTextAndIcon(
                    exam.isArchived() ? "Restore from Archive" : "Archive Exam",
                    R.drawable.msg_archive
            );
        }
    }

    private void openStudentPreview() {
        if (destroyed || exam == null) {
            return;
        }
        EveExamModels.ExamSummary summary = new EveExamModels.ExamSummary(
                exam.id, exam.examName, exam.timeLimitMinutes, exam.category,
                exam.questionCount, exam.testNumber, exam.negativeMarkingText,
                exam.parentExamId, exam.publishMode, exam.lastGenerationTimeMs, 0, exam.testNumber, 0,
                false, exam.avatarUrl, exam.avatarEmoji, exam.avatarColor,
                exam.syllabusUrl, exam.syllabusFileName, exam.cutoffs, exam.autoGenCount, exam.aiLanguage);
        EveAdminUiChrome.safePresentFragment(this, new EveExamTestsFragment(summary));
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

    public static String formatAutoGenCountLabel(int count) {
        int clamped = Math.max(1, Math.min(10, count));
        return clamped + " / day";
    }

    @NonNull
    public static String formatEasyBoosterCycleLabel(int easyEveryNTests) {
        if (easyEveryNTests < 2 || easyEveryNTests > 10) {
            return "Off";
        }
        if (easyEveryNTests == 2) return "Every 2nd";
        if (easyEveryNTests == 3) return "Every 3rd";
        return "Every " + easyEveryNTests + "th";
    }

    public static int parseNextTestNumberIndex(@Nullable String testNumber) {
        if (TextUtils.isEmpty(testNumber)) return 1;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*$").matcher(testNumber.trim());
        if (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                return Math.max(1, v);
            } catch (NumberFormatException ignored) {
            }
        }
        return 1;
    }

    @NonNull
    public static String formatDifficultyDisplayLabel(@Nullable String rawDifficulty) {
        String d = rawDifficulty != null ? rawDifficulty.trim().toLowerCase(Locale.US) : "";
        if ("easy".equals(d)) return "Easy";
        if ("medium".equals(d)) return "Medium";
        if ("hard".equals(d)) return "Hard";
        if ("adaptive".equals(d)) return "Adaptive";
        return "Mixed";
    }

    @NonNull
    public static String formatNextTestDifficultyPreview(@Nullable EveAdminModels.AdminExamItem exam) {
        if (exam == null) return "Next Test (#1): Mixed";
        return formatNextTestDifficultyPreview(exam.aiDifficulty, exam.easyEveryNTests, exam.testNumber);
    }

    @NonNull
    public static String formatNextTestDifficultyPreview(
            @Nullable String baseDifficulty,
            int easyEveryNTests,
            @Nullable String testNumber) {
        int nextNum = parseNextTestNumberIndex(testNumber);
        String baseLabel = formatDifficultyDisplayLabel(baseDifficulty);
        if (easyEveryNTests >= 2 && easyEveryNTests <= 10) {
            int rem = nextNum % easyEveryNTests;
            if (rem == 0) {
                return "Next Test (#" + nextNum + "): Easy Booster";
            }
            int remaining = easyEveryNTests - rem;
            return "Next Test (#" + nextNum + "): " + baseLabel + " \u2022 Easy in " + remaining;
        }
        return "Next Test (#" + nextNum + "): " + baseLabel;
    }

    private void openEasyBoosterCyclePicker() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        final CharSequence[] options = new CharSequence[] {
                "Off (always base difficulty)",
                "Every 3rd test",
                "Every 4th test",
                "Every 5th test",
                "Custom (2–10)..."
        };
        int[] icons = new int[] {
                R.drawable.msg_block, R.drawable.msg_retry, R.drawable.msg_retry,
                R.drawable.msg_retry, R.drawable.msg_edit
        };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Easy Booster Cycle",
                options,
                icons,
                which -> {
                    if (which == 0) saveEasyEveryNTests(0);
                    else if (which == 1) saveEasyEveryNTests(3);
                    else if (which == 2) saveEasyEveryNTests(4);
                    else if (which == 3) saveEasyEveryNTests(5);
                    else if (which == 4) openCustomEasyCycleDialog();
                });
    }

    private void openCustomEasyCycleDialog() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(24), dp(8), dp(24), dp(4));

        EditTextBoldCursor input = new EditTextBoldCursor(act);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setText(exam.easyEveryNTests >= 2 ? String.valueOf(exam.easyEveryNTests) : "3");
        input.setSelection(input.getText() != null ? input.getText().length() : 0);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        input.setHint("Enter 2 to 10");
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        showDialog(new AlertDialog.Builder(act, rp)
                .setTitle("Custom Easy Booster Cycle (2–10)")
                .setView(container)
                .setPositiveButton("Save", (d, w) -> {
                    String raw = input.getText() != null ? input.getText().toString().trim() : "";
                    int parsed;
                    try {
                        parsed = Integer.parseInt(raw);
                    } catch (Throwable ignored) {
                        BulletinFactory.of(this).createErrorBulletin("Enter a number between 2 and 10.").show();
                        return;
                    }
                    if (parsed < 2 || parsed > 10) {
                        BulletinFactory.of(this).createErrorBulletin("Enter a number between 2 and 10.").show();
                        return;
                    }
                    saveEasyEveryNTests(parsed);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void saveEasyEveryNTests(int nextCycle) {
        if (destroyed || exam == null) return;
        int normalized = (nextCycle >= 2 && nextCycle <= 10) ? nextCycle : 0;
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                exam = exam.withEasyEveryNTests(normalized);
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save Easy Booster Cycle.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateExamEasyEveryNTests(token, exam.id, normalized);
            repo.postSuccess(cb, "Easy Booster Cycle: " + formatEasyBoosterCycleLabel(normalized));
        });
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
        Theme.ResourcesProvider rp = getResourceProvider();
        boolean hasSyllabus = !TextUtils.isEmpty(exam.syllabusFileName) || !TextUtils.isEmpty(exam.syllabusUrl);
        String plainExamName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName);

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(0, dp(14), 0, dp(6));

        TextView titleTv = new TextView(act);
        titleTv.setText("Syllabus PDF");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        titleTv.setPadding(dp(20), 0, dp(20), dp(4));
        container.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView metaTv = new TextView(act);
        if (hasSyllabus) {
            StringBuilder meta = new StringBuilder();
            meta.append(!TextUtils.isEmpty(exam.syllabusFileName) ? exam.syllabusFileName : "syllabus.pdf");
            if (exam.syllabusSizeBytes > 0L) {
                meta.append(" \u2022 ").append(AndroidUtilities.formatFileSize(exam.syllabusSizeBytes));
            }
            if (exam.syllabusUploadedAtMs > 0L) {
                meta.append(" \u2022 ").append(EveAdminUiChrome.formatDateTime(exam.syllabusUploadedAtMs));
            }
            metaTv.setText(meta.toString());
        } else if (!TextUtils.isEmpty(exam.syllabusOutline)) {
            metaTv.setText(plainExamName + " \u2022 AI Outline:\n" + exam.syllabusOutline.trim());
        } else {
            metaTv.setText(plainExamName + " \u2022 Max 18 MB PDF");
        }
        metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        metaTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        metaTv.setPadding(dp(20), 0, dp(20), dp(10));
        container.addView(metaTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        BottomSheet sheet = new BottomSheet.Builder(act, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(container)
                .create();

        if (hasSyllabus) {
            addSyllabusSheetRow(act, rp, container, sheet, "Open / Preview PDF", R.drawable.msg_openin, false, () ->
                    org.telegram.ui.eve.exams.EvePdfHelper.openSyllabusPdfDirectly(
                            this, exam.id, plainExamName, exam.syllabusUrl, exam.syllabusFileName));
            addSyllabusSheetRow(act, rp, container, sheet, "Ingest PDF Text to Outline", R.drawable.msg_view_file, false,
                    this::ingestSyllabusPdfNow);
            addSyllabusSheetRow(act, rp, container, sheet, "Edit Syllabus Outline", R.drawable.msg_edit, false,
                    this::showEditSyllabusOutlineDialog);
            addSyllabusSheetRow(act, rp, container, sheet, "Replace PDF", R.drawable.msg_folders, false,
                    this::launchSyllabusPdfPicker);
            addSyllabusSheetRow(act, rp, container, sheet, "Copy Syllabus Link", R.drawable.msg_copy, false,
                    this::copySyllabusLinkToClipboard);
            if (!childSubExams.isEmpty()) {
                addSyllabusSheetRow(act, rp, container, sheet, "Share Syllabus to Sub-Exams", R.drawable.msg_share, false,
                        this::shareSyllabusToSubExamsNow);
            }
            addSyllabusSheetRow(act, rp, container, sheet, "Reassign to Another Exam", R.drawable.msg_forward, false,
                    this::promptReassignSyllabus);
            addSyllabusSheetRow(act, rp, container, sheet, "Remove Syllabus", R.drawable.msg_delete, true,
                    this::removeSyllabusNow);
        } else {
            addSyllabusSheetRow(act, rp, container, sheet, "Upload Syllabus PDF (<= 18 MB)", R.drawable.msg_folders, false,
                    this::launchSyllabusPdfPicker);
            addSyllabusSheetRow(act, rp, container, sheet, "Edit Syllabus Outline", R.drawable.msg_edit, false,
                    this::showEditSyllabusOutlineDialog);
        }
        showDialog(sheet);
    }

    private void openExamDifficultyPicker() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        final String[] labels = new String[] {
                "Mixed (Balanced)",
                "Easy",
                "Medium",
                "Hard",
                "Adaptive (Auto from Student Scores)"
        };
        final String[] values = new String[] { "mixed", "easy", "medium", "hard", "adaptive" };
        int[] icons = new int[] {
                R.drawable.msg_settings, R.drawable.msg_select, R.drawable.msg_list,
                R.drawable.msg_warning, R.drawable.msg_bot
        };
        EveAdminDialogUi.showIconActionSheet(this, "Difficulty Calibration", labels, icons, which -> {
            if (which < 0 || which >= values.length) return;
            String nextDiff = values[which];
            EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                @Override
                public void onSuccess(String msg) {
                    if (destroyed) return;
                    exam = exam.withDifficulty(nextDiff);
                    updateList();
                    BulletinFactory.of(EveAdminExamDetailFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, msg).show();
                    notifyParentAndReload();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    BulletinFactory.of(EveAdminExamDetailFragment.this)
                            .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save difficulty.").show();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                repo.updateExamDifficulty(token, exam.id, nextDiff);
                repo.postSuccess(cb, "Difficulty: " + formatDifficultyDisplayLabel(nextDiff));
            });
        });
    }

    private void resumeAutoPausedSchedules() {
        if (destroyed || exam == null) return;
        boolean resumeFull = (healthSummary != null && healthSummary.autoPaused) || exam.isFullAutoPaused();
        boolean resumeTopic = (healthSummary != null && healthSummary.topicAutoPaused) || exam.isTopicAutoPaused();
        if (!resumeFull && !resumeTopic) {
            resumeFull = true;
        }
        final boolean doFull = resumeFull;
        final boolean doTopic = resumeTopic;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Autopilot resumed").show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to resume autopilot.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.resumeExamAutoGeneration(token, exam.id, doFull, doTopic);
            repo.postSuccess(cb, null);
        });
    }

    private void showEditSyllabusOutlineDialog() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(12), dp(20), dp(8));

        TextView hintTv = new TextView(act);
        hintTv.setText("Review or edit syllabus text used for AI test & topic generation (max 4000 chars):");
        hintTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        hintTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        container.addView(hintTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        EditTextBoldCursor input = new EditTextBoldCursor(act);
        input.setText(exam.syllabusOutline != null ? exam.syllabusOutline : "");
        input.setHint("Paste units, topics, and weightage...");
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp));
        input.setSingleLine(false);
        input.setMinLines(5);
        input.setMaxLines(12);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setFilters(new InputFilter[] { new InputFilter.LengthFilter(4000) });
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(act, rp)
                .setTitle("Syllabus Outline")
                .setView(container)
                .setPositiveButton("Save", (d, w) -> {
                    String nextOutline = input.getText() != null ? input.getText().toString().trim() : "";
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            exam = exam.withSyllabusOutline(nextOutline);
                            updateList();
                            BulletinFactory.of(EveAdminExamDetailFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Syllabus outline saved").show();
                            notifyParentAndReload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminExamDetailFragment.this)
                                    .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save outline.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.updateExamSyllabusOutline(token, exam.id, nextOutline);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(input));
        showDialog(dialog);
    }

    private void ingestSyllabusPdfNow() {
        if (destroyed || exam == null || ingestPdfBusy) return;
        ingestPdfBusy = true;
        updateList();
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Extracting text from Syllabus PDF...").show();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                ingestPdfBusy = false;
                String outline = data != null ? data.optString("syllabusOutline", "") : "";
                boolean updated = data != null && data.optBoolean("updated", false);
                String msg = data != null ? data.optString("message", "") : "";
                if (updated && !TextUtils.isEmpty(outline)) {
                    exam = exam.withSyllabusOutline(outline);
                    BulletinFactory.of(EveAdminExamDetailFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, !msg.isEmpty() ? msg : "Syllabus PDF ingested").show();
                    notifyParentAndReload();
                } else {
                    updateList();
                    BulletinFactory.of(EveAdminExamDetailFragment.this)
                            .createSimpleBulletin(R.raw.info, !msg.isEmpty() ? msg : "No readable text found in PDF.").show();
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                ingestPdfBusy = false;
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "PDF ingest failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.ingestExamSyllabusPdf(token, exam.id)));
    }

    private void fillMissingTopicsNow() {
        if (destroyed || exam == null || fillMissingBusy) return;
        fillMissingBusy = true;
        updateList();
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Generating Part 1 for missing topics...").show();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                fillMissingBusy = false;
                int genCount = data != null ? data.optInt("generatedCount", 0) : 0;
                int remaining = data != null ? data.optInt("remainingMissing", 0) : 0;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check,
                                "Generated " + genCount + " topic test" + (genCount == 1 ? "" : "s")
                                        + (remaining > 0 ? (" \u2022 " + remaining + " remaining") : ""))
                        .show();
                topicsLoadedOnce = false;
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                fillMissingBusy = false;
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Fill missing topics failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fillMissingExamTopics(token, exam.id)));
    }

    private void showTopicAutopilotBottomSheet() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        final boolean[] enabledState = new boolean[] { exam.topicAutoGenEnabled };
        final int[] qsState = new int[] { exam.topicQuestionsPerTest > 0 ? exam.topicQuestionsPerTest : 20 };
        final int[] setsState = new int[] { exam.topicTargetSetsPerTopic > 0 ? exam.topicTargetSetsPerTopic : 3 };
        final int[] paceState = new int[] { exam.topicDailyCount > 0 ? exam.topicDailyCount : 1 };

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(0, dp(12), 0, dp(10));

        TextView titleTv = new TextView(act);
        titleTv.setText("Topic Autopilot");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        titleTv.setPadding(dp(20), 0, dp(20), dp(4));
        container.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        NotificationsCheckCell toggleCell = new NotificationsCheckCell(act, 21, 60, false, rp);
        toggleCell.setDrawLine(false);
        Runnable syncToggle = () -> toggleCell.setTextAndValueAndCheck(
                "Weighted Round-Robin Topic Autopilot",
                enabledState[0] ? "Generates topic tests daily in weighted round-robin" : "Off \u2022 Tap to enable nightly topic generation",
                enabledState[0],
                false);
        syncToggle.run();
        toggleCell.setOnClickListener(v -> {
            enabledState[0] = !enabledState[0];
            syncToggle.run();
        });
        container.addView(toggleCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        addChipGroup(act, rp, container, "Questions per Topic Test",
                new int[] { 10, 15, 20, 25, 30, 50 },
                new String[] { "10", "15", "20", "25", "30", "50" },
                qsState);
        addChipGroup(act, rp, container, "Target Sets per Topic",
                new int[] { 1, 2, 3, 5, 8 },
                new String[] { "1", "2", "3", "5", "8" },
                setsState);
        addChipGroup(act, rp, container, "Daily Pace (Topic Tests / Day)",
                new int[] { 1, 2, 3, 5 },
                new String[] { "1/day", "2/day", "3/day", "5/day" },
                paceState);

        ScrollView scroll = new ScrollView(act);
        scroll.addView(container);

        BottomSheet sheet = new BottomSheet.Builder(act, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(scroll)
                .create();

        int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        BottomSheet.BottomSheetCell saveCell = new BottomSheet.BottomSheetCell(act, 0, rp);
        saveCell.setTextAndIcon("Save Topic Autopilot Settings", R.drawable.msg_select);
        saveCell.setTextColor(accentBlue);
        saveCell.setIconColor(accentBlue);
        saveCell.setOnClickListener(v -> {
            sheet.dismiss();
            saveTopicAutopilotSettings(enabledState[0], qsState[0], setsState[0], paceState[0]);
        });
        container.addView(saveCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        BottomSheet.BottomSheetCell fillCell = new BottomSheet.BottomSheetCell(act, 0, rp);
        fillCell.setTextAndIcon("Fill Missing Topics Now", R.drawable.msg_bot);
        fillCell.setOnClickListener(v -> {
            sheet.dismiss();
            fillMissingTopicsNow();
        });
        container.addView(fillCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        showDialog(sheet);
    }

    private void addChipGroup(
            Context ctx,
            Theme.ResourcesProvider rp,
            LinearLayout parent,
            String label,
            int[] values,
            String[] labels,
            int[] stateRef) {
        TextView hdr = new TextView(ctx);
        hdr.setText(label);
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        hdr.setTypeface(AndroidUtilities.bold());
        hdr.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        hdr.setPadding(dp(20), dp(10), dp(20), dp(6));
        parent.addView(hdr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(20), 0, dp(20), dp(4));

        final TextView[] chipViews = new TextView[values.length];
        Runnable syncChips = () -> {
            int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            for (int i = 0; i < values.length; i++) {
                boolean active = values[i] == stateRef[0];
                chipViews[i].setTextColor(active ? blue : text);
                chipViews[i].setBackground(Theme.createRoundRectDrawable(
                        dp(8), active ? Theme.multAlpha(blue, 0.16f) : gray));
            }
        };

        for (int i = 0; i < values.length; i++) {
            final int val = values[i];
            TextView chip = new TextView(ctx);
            chip.setText(labels[i]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(6), dp(8), dp(6), dp(8));
            chip.setOnClickListener(v -> {
                stateRef[0] = val;
                syncChips.run();
            });
            chipViews[i] = chip;
            row.addView(chip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f,
                    i == 0 ? 0 : 3, 0, i == values.length - 1 ? 0 : 3, 0));
        }
        syncChips.run();
        parent.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void saveTopicAutopilotSettings(boolean enabled, int qsPerTest, int targetSets, int dailyCount) {
        if (destroyed || exam == null) return;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                exam = exam.withTopicAutopilot(enabled, qsPerTest, targetSets, dailyCount);
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check,
                                "Topic Autopilot " + (enabled ? "ON" : "OFF") + " (" + qsPerTest + " Qs, " + dailyCount + "/day)")
                        .show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save Topic Autopilot.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateTopicAutopilotSettings(token, exam.id, enabled, qsPerTest, targetSets, dailyCount);
            repo.postSuccess(cb, null);
        });
    }

    private void addSyllabusSheetRow(
            Context context,
            Theme.ResourcesProvider rp,
            LinearLayout container,
            BottomSheet sheet,
            String label,
            int iconRes,
            boolean destructive,
            Runnable action) {
        BottomSheet.BottomSheetCell cell = new BottomSheet.BottomSheetCell(context, 0, rp);
        cell.setTextAndIcon(label, iconRes);
        if (destructive) {
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            cell.setTextColor(red);
            cell.setIconColor(red);
        }
        cell.setOnClickListener(v -> {
            sheet.dismiss();
            if (action != null) {
                action.run();
            }
        });
        container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
    }

    private void copySyllabusLinkToClipboard() {
        if (exam == null) return;
        String pathOrUrl = !TextUtils.isEmpty(exam.syllabusUrl)
                ? exam.syllabusUrl.trim()
                : ("/api/exams/" + exam.id + "/syllabus");
        String resolvedUrl = EveBackendClient.resolveMediaUrl(pathOrUrl);
        if (TextUtils.isEmpty(resolvedUrl)) {
            BulletinFactory.of(this).createErrorBulletin("Syllabus link is unavailable.").show();
            return;
        }
        AndroidUtilities.addToClipboard(resolvedUrl);
        BulletinFactory.of(this).createCopyBulletin("Syllabus link copied").show();
    }

    private void shareSyllabusToSubExamsNow() {
        if (destroyed || exam == null || childSubExams.isEmpty()) return;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Sharing syllabus to sub-exams...").show();
        EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
            @Override
            public void onSuccess(Integer sharedCount) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check,
                                "Shared syllabus to " + sharedCount + " sub-exam" + (sharedCount == 1 ? "" : "s")).show();
                notifyParentAndReload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to share syllabus.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.shareSyllabusToSubExams(token, exam.id)));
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
        long reportedSize = queryUriFileSize(act, uri);
        if (reportedSize > MAX_SYLLABUS_BYTES) {
            BulletinFactory.of(this).createErrorBulletin(
                    "PDF exceeds 18 MB limit (" + AndroidUtilities.formatFileSize(reportedSize) + ").").show();
            return;
        }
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
                repo.postError(cb, ex.getMessage() != null ? ex.getMessage() : "Could not read selected PDF.", 0, "readSyllabusPdf");
                return;
            }
            if (bytes == null || bytes.length == 0) {
                repo.postError(cb, "Could not read selected PDF or file exceeds 18MB.", 0, "readSyllabusPdf");
                return;
            }
            String fileName = EveAdminExamPromptFragment.resolveFileName(act, uri);
            repo.uploadExamSyllabusPdf(token, exam.id, fileName, bytes);
            repo.postSuccess(cb, fileName);
        });
    }

    private static long queryUriFileSize(Context context, android.net.Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !cursor.isNull(idx)) {
                    return cursor.getLong(idx);
                }
            }
        } catch (Throwable ignored) {
        }
        return -1L;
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
        avatarPicker.open(
                exam.hasCustomAvatar(),
                "Apply DP to All Mock Tests",
                R.drawable.msg_photos,
                this::showApplyDpToAllTestsDialog);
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
        boolean hasBytes = bytes != null && bytes.length > 0;
        boolean hasDescriptor = !TextUtils.isEmpty(avatarEmojiDescriptor);
        if (destroyed || exam == null || (!hasBytes && !hasDescriptor)) return;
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
        if (destroyed || exam == null) return;
        boolean hasBytes = bytes != null && bytes.length > 0;
        boolean hasDescriptor = !TextUtils.isEmpty(avatarEmojiDescriptor);
        if (!hasBytes && !hasDescriptor) return;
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
            JSONObject res = hasBytes
                    ? repo.uploadExamAvatarImage(token, exam.id, bytes, mimeType, avatarEmojiDescriptor)
                    : repo.setExamAvatarEmoji(token, exam.id, avatarEmojiDescriptor, null, true);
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
}
