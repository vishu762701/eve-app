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
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamTestsFragment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * Clean Exam / Sub-Exam Management Workspace:
 * <ul>
 *     <li>Parent Container Exam (has >= 1 Sub-Exam): one-page folder view (no tabs).</li>
 *     <li>Leaf Exam / Sub-Exam: 3 clean Telegram pill tabs ({@code Tests} | {@code Syllabus} | {@code Settings}).</li>
 * </ul>
 */
public class EveAdminExamDetailFragment extends BaseFragment {

    public static final int TAB_TESTS = 0;
    public static final int TAB_SYLLABUS = 1;
    public static final int TAB_SETTINGS = 2;

    private static final int REQ_PICK_SYLLABUS_PDF = 6402;
    private static final int REQ_PICK_AI_SYLLABUS_PDF = 6404;
    private static final int MAX_AI_SYLLABUS_PDF_BYTES = 5 * 1024 * 1024;
    private static final int MAX_SYLLABUS_BYTES = 18 * 1024 * 1024;
    private static final int MENU_MORE = 10;
    private static final int SUB_PREVIEW = 11;
    private static final int SUB_CLONE = 15;
    private static final int SUB_ADD_SUB_EXAM = 16;
    private static final int SUB_TOGGLE_PUBLISH = 12;
    private static final int SUB_ARCHIVE = 13;
    private static final int SUB_DELETE = 14;

    private static final int ID_EXAM_HEADER = 96;
    private static final int ID_RETRY_CATALOG = 99;
    static final int ID_HEALTH_CARD = 111;

    static final int ID_QUESTION_BANK = 102;
    static final int ID_SYLLABUS = 103;
    static final int ID_EDIT_SYLLABUS_OUTLINE = 113;
    static final int ID_INGEST_SYLLABUS_PDF = 114;
    static final int ID_OFFICIAL_SYLLABUS_URL = 116;
    private static final int ID_EXAM_STATUS = 117;
    private static final int ID_LEGACY_DIRECT_TESTS = 104;
    static final int ID_TOPICS_HUB = 105;
    static final int ID_QUESTION_FRESHNESS = 106;
    static final int ID_FULL_MOCKS_ROW = 107;
    static final int ID_TOPIC_TESTS_ROW = 108;
    static final int ID_PYQ_TESTS_ROW = 115;
    static final int ID_PENDING_REVIEW_ROW = 109;
    static final int ID_SETUP_READINESS = 120;
    static final int ID_AI_FETCH_SYLLABUS = 121;
    @Nullable private AlertDialog aiSyllabusProgressDialog;
    private boolean aiSyllabusBusy = false;

    static final int ID_EDIT_SETTINGS = 201;
    static final int ID_LEADERBOARD_APPEARANCE = 213;
    static final int ID_EXAM_INSIGHTS = 214;
    static final int ID_GENERATE_TEST = 202;
    static final int ID_CREATE_WITH_GEMINI = 218;

    private static final int ID_ADD_SUB_EXAM = 350;
    private static final int ID_REORDER_SUB_EXAMS = 351;
    private static final int BASE_SUB_EXAM_ID = 1200;

    private SimpleActionBarMenuItem moreMenuItem;
    @Nullable private ActionBarMenuSubItem cloneMenuItem;
    @Nullable private ActionBarMenuSubItem addSubExamMenuItem;
    @Nullable private ActionBarMenuSubItem togglePublishSubItem;
    @Nullable private ActionBarMenuSubItem archiveSubItem;
    @Nullable private ActionBarMenuSubItem deleteSubItem;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Runnable onExamMutated;
    @Nullable private final EveAdminModels.AdminProfile overrideAdminProfile;
    private EveAdminModels.AdminExamItem exam;
    private List<EveAdminModels.AdminExamItem> allExams = Collections.emptyList();
    private List<EveAdminModels.AdminExamItem> childSubExams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> allTests = Collections.emptyList();
    private List<EveAdminModels.ExamTopicItem> examTopics = Collections.emptyList();
    @Nullable private EveAdminModels.QuestionFreshnessSummary freshnessSummary;
    @Nullable private EveAdminModels.ExamHealthSummary healthSummary;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private FrameLayout tabsContainer;
    @Nullable private ViewPagerFixed.TabsView tabsView;
    @Nullable private ViewPagerFixed viewPager;
    private final UniversalRecyclerView[] tabListViews = new UniversalRecyclerView[3];
    private int lastActionBarBottomPx = 0;
    private int lastNavBarInsetPx = 0;
    private EveTelegramAvatarPicker avatarPicker;
    private int activeTab = TAB_TESTS;
    private boolean subExamReorderMode = false;
    private boolean loadingCatalog = false;
    private boolean topicsLoadedOnce = false;
    private boolean topicsLoading = false;
    private boolean ingestPdfBusy = false;
    private boolean freshnessRequested = false;
    private boolean healthRequested = false;
    private String catalogError = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reloadCatalog);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reloadCatalog);

    public static boolean canManageExams(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS);
    }

    public static boolean canAccessGeneratedTests(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminExamsFragment.canAccessGeneratedTests(profile);
    }

    public static boolean canAccessQuestionBank(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminExamsFragment.canAccessFreshness(profile);
    }

    public static boolean canAccessFreshness(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminExamsFragment.canAccessFreshness(profile);
    }

    public static boolean canAccessSyllabusPdf(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_SYLLABUS);
    }

    public static boolean canIngestSyllabusPdf(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS);
    }

    public static boolean canAccessTopics(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminExamsFragment.canAccessTopics(profile);
    }

    public static boolean canAccessExamInsights(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
    }

    public static boolean canAccessExamHealth(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
    }

    private boolean hasManageExamsRight() {
        return overrideAdminProfile != null
                ? canManageExams(overrideAdminProfile)
                : EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS);
    }

    private boolean hasGeneratedTestsRight() {
        return overrideAdminProfile != null
                ? canAccessGeneratedTests(overrideAdminProfile)
                : EveAdminUiChrome.hasAnyCachedAdminRight(
                        EveAdminModels.RIGHT_MANAGE_EXAMS,
                        EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
    }

    private boolean hasQuestionBankRight() {
        return overrideAdminProfile != null
                ? canAccessQuestionBank(overrideAdminProfile)
                : EveAdminUiChrome.hasAnyCachedAdminRight(
                        EveAdminModels.RIGHT_MANAGE_EXAMS,
                        EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

    private boolean hasFreshnessRight() {
        return hasQuestionBankRight();
    }

    private boolean hasSyllabusPdfRight() {
        return overrideAdminProfile != null
                ? canAccessSyllabusPdf(overrideAdminProfile)
                : EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_SYLLABUS);
    }

    private boolean hasIngestSyllabusRight() {
        return overrideAdminProfile != null
                ? canIngestSyllabusPdf(overrideAdminProfile)
                : EveAdminUiChrome.hasAnyCachedAdminRight(
                        EveAdminModels.RIGHT_MANAGE_EXAMS,
                        EveAdminModels.RIGHT_MANAGE_SYLLABUS);
    }

    private boolean hasTopicsRight() {
        return overrideAdminProfile != null
                ? canAccessTopics(overrideAdminProfile)
                : EveAdminUiChrome.hasAnyCachedAdminRight(
                        EveAdminModels.RIGHT_MANAGE_EXAMS,
                        EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                        EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                        EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

    private boolean hasExamInsightsRight() {
        return overrideAdminProfile != null
                ? canAccessExamInsights(overrideAdminProfile)
                : EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
    }

    private boolean hasExamHealthRight() {
        return overrideAdminProfile != null
                ? canAccessExamHealth(overrideAdminProfile)
                : EveAdminUiChrome.hasAnyCachedAdminRight(
                        EveAdminModels.RIGHT_MANAGE_EXAMS,
                        EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                        EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                        EveAdminModels.RIGHT_MANAGE_QUESTIONS,
                        EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
    }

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
        boolean hasSyllabus = (exam.syllabusFileName != null && !exam.syllabusFileName.trim().isEmpty())
                || (exam.syllabusUrl != null && !exam.syllabusUrl.trim().isEmpty());
        boolean hasTests = directTests > 0;
        boolean hasPrompt = (exam.aiPrompt != null && !exam.aiPrompt.trim().isEmpty())
                || (exam.generationPrompt != null && !exam.generationPrompt.trim().isEmpty());
        return new ReadinessStatus(hasAvatar, hasSyllabus, hasTests, hasPrompt);
    }

    @NonNull
    public static String buildSubExamSubtitle(@NonNull EveAdminModels.AdminExamItem sub) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %s",
                sub.timeLimitMinutes, sub.questionCount, formatNegativeMarkingRule(sub.negativeMarkingText)));
        boolean hasSyllabus = (sub.syllabusFileName != null && !sub.syllabusFileName.trim().isEmpty())
                || (sub.syllabusUrl != null && !sub.syllabusUrl.trim().isEmpty());
        sb.append(hasSyllabus ? " \u2022 Syllabus \u2713" : " \u2022 No Syllabus");
        return sb.toString();
    }

    public EveAdminExamDetailFragment(
            EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> initialTests,
            @Nullable Runnable onExamMutated) {
        this(exam, initialTests, onExamMutated, null);
    }

    public EveAdminExamDetailFragment(
            EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> initialTests,
            @Nullable Runnable onExamMutated,
            @Nullable EveAdminModels.AdminProfile overrideAdminProfile) {
        this(exam, initialTests, onExamMutated, overrideAdminProfile, TAB_TESTS);
    }

    public EveAdminExamDetailFragment(
            EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> initialTests,
            @Nullable Runnable onExamMutated,
            @Nullable EveAdminModels.AdminProfile overrideAdminProfile,
            int initialTab) {
        this.exam = exam;
        this.allTests = initialTests != null ? initialTests : Collections.emptyList();
        this.onExamMutated = onExamMutated;
        this.overrideAdminProfile = overrideAdminProfile;
        this.activeTab = (initialTab >= TAB_TESTS && initialTab <= TAB_SETTINGS) ? initialTab : TAB_TESTS;
    }

    @NonNull
    public static String formatExamStatusBadge(@Nullable String publishMode) {
        if ("archived".equalsIgnoreCase(publishMode)) return "Archived";
        if ("draft".equalsIgnoreCase(publishMode)) return "Draft";
        if ("paused".equalsIgnoreCase(publishMode)) return "Paused";
        return "Live";
    }

    public static int resolveExamStatusBadgeStyle(@Nullable String publishMode) {
        if ("draft".equalsIgnoreCase(publishMode)) return EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE;
        if ("paused".equalsIgnoreCase(publishMode) || "archived".equalsIgnoreCase(publishMode)) {
            return EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
        }
        return EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
    }

    @NonNull
    public static String resolveSubExamStatusBadge(@NonNull EveAdminModels.AdminExamItem sub, int subTests) {
        if (sub.isArchived()) return "Archived";
        if (sub.isDraft()) return "Draft";
        if (sub.isPaused()) return "Paused";
        return subTests + (subTests == 1 ? " test" : " tests");
    }

    public static int resolveSubExamStatusBadgeStyle(@NonNull EveAdminModels.AdminExamItem sub) {
        if (sub.isDraft()) return EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE;
        if (sub.isPaused() || sub.isArchived()) return EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
        return EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
    }

    @NonNull
    public static String buildStatusRowSubtitle(@Nullable String publishMode) {
        String norm = EveAdminDialogUi.normalizePublishMode(publishMode);
        if ("archived".equals(norm)) return "Archived \u2014 hidden from students";
        if ("draft".equals(norm)) return "Draft \u2014 hidden from students";
        if ("paused".equals(norm)) return "Paused \u2014 hidden from students";
        if ("inherit".equals(norm)) return "Inherit (Live) \u2014 visible to students";
        return "Live \u2014 visible to students";
    }

    public static boolean shouldConfirmStatusHiding(@Nullable String currentMode, @Nullable String targetMode) {
        String cur = EveAdminDialogUi.normalizePublishMode(currentMode);
        String next = EveAdminDialogUi.normalizePublishMode(targetMode);
        boolean currentlyVisible = "live".equals(cur) || "inherit".equals(cur);
        boolean nextHidden = "paused".equals(next) || "draft".equals(next) || "archived".equals(next);
        return currentlyVisible && nextHidden;
    }

    @NonNull
    public static String formatLanguageDisplayLabel(@Nullable String rawLang) {
        String l = rawLang != null ? rawLang.trim().toLowerCase(Locale.US) : "";
        if ("hindi".equals(l)) return "Hindi";
        if ("english".equals(l)) return "English";
        return "Bilingual";
    }

    @NonNull
    public static String buildAiGenerationSummary(@NonNull EveAdminModels.AdminExamItem exam) {
        boolean hasPrompt = !TextUtils.isEmpty(exam.aiPrompt) || !TextUtils.isEmpty(exam.generationPrompt);
        String promptState = hasPrompt ? "Prompt set" : "Prompt empty";
        return promptState
                + " \u2022 " + formatLanguageDisplayLabel(exam.aiLanguage)
                + " \u2022 " + formatDifficultyDisplayLabel(exam.aiDifficulty);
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
        String neg = (exam.negativeMarkingText == null || exam.negativeMarkingText.trim().isEmpty() || "0".equals(exam.negativeMarkingText))
                ? "0 neg"
                : ("-" + exam.negativeMarkingText + " neg");
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %s \u2022 %s",
                exam.timeLimitMinutes, exam.questionCount, neg, mode));
        if (exam.markingRules != null && exam.markingRules.omrFifthOptionEnabled) {
            sb.append(" \u2022 OMR E");
        }
        if ("premium".equalsIgnoreCase(exam.accessRule)) {
            sb.append(" \u2022 Premium");
        } else if ("first_n_free".equalsIgnoreCase(exam.accessRule)) {
            sb.append(" \u2022 ").append(Math.max(1, exam.freeMockLimit)).append(" Free");
        }
        if (exam.targetExamDate != null && !exam.targetExamDate.trim().isEmpty()) {
            sb.append(" \u2022 Target ").append(exam.targetExamDate.trim());
        }
        return sb.toString();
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
        if (!isParentContainer(childSubExams) && activeTab >= TAB_TESTS && activeTab <= TAB_SETTINGS
                && tabListViews[activeTab] != null) {
            return tabListViews[activeTab];
        }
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
                uploadAvatarBytes(imageBytes, mimeType, null);
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                uploadAvatarBytes(fallbackPngBytes, mimeType, descriptor);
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
                uploadAvatarBytes(fallbackPngBytes, mimeType, descriptor);
            }

            @Override
            public void onAvatarRemoved() {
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
                        } else if (id == SUB_CLONE && exam != null && hasManageExamsRight()) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminExamDetailFragment.this,
                                    EveAdminExamEditorFragment.forCloneExam(exam, EveAdminExamDetailFragment.this::notifyParentAndReload));
                        } else if (id == SUB_ADD_SUB_EXAM && exam != null && hasManageExamsRight()) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminExamDetailFragment.this,
                                    EveAdminExamEditorFragment.forCreateSubExam(exam, EveAdminExamDetailFragment.this::notifyParentAndReload));
                        } else if (id == SUB_TOGGLE_PUBLISH && exam != null && hasManageExamsRight()) {
                            boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
                            requestPublishModeChange(canPublish ? "live" : "paused");
                        } else if (id == SUB_ARCHIVE && exam != null && hasManageExamsRight()) {
                            requestPublishModeChange(exam.isArchived() ? "paused" : "archived");
                        } else if (id == SUB_DELETE && exam != null && hasManageExamsRight()) {
                            confirmSafeDeleteExam();
                        }
                    }
                },
                this::updateTabsThemeColors
        );
        chrome = setupChrome;
        listView = setupChrome.listView;
        listView.setReorderLongPressEnabled(hasManageExamsRight());
        if (hasManageExamsRight()) {
            listView.listenReorder(this::handleSubExamsReorder);
        }
        setupSwipeTabsPager(context, setupChrome);
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            moreMenuItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreMenuItem.setContentDescription("Exam Actions");
            moreMenuItem.addSubItem(SUB_PREVIEW, R.drawable.msg_openin, "Preview Student View");
            cloneMenuItem = moreMenuItem.addSubItem(SUB_CLONE, R.drawable.msg_copy, "Clone Exam");
            addSubExamMenuItem = moreMenuItem.addSubItem(SUB_ADD_SUB_EXAM, R.drawable.msg_add, "Add Sub-Exam");
            togglePublishSubItem = moreMenuItem.addSubItem(SUB_TOGGLE_PUBLISH, R.drawable.msg_block, "Pause Exam");
            archiveSubItem = moreMenuItem.addSubItem(SUB_ARCHIVE, R.drawable.msg_archive, "Archive Exam");
            moreMenuItem.addColoredGap();
            deleteSubItem = moreMenuItem.addSubItem(SUB_DELETE, R.drawable.msg_delete, "Delete Exam");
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
        dismissAiSyllabusProgress();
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
        if (requestCode == REQ_PICK_AI_SYLLABUS_PDF && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            handlePickedAiSyllabusPdf(data.getData());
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
                loadActiveTabSecondaryDataIfNeeded();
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

    private void loadActiveTabSecondaryDataIfNeeded() {
        if (destroyed || exam == null || isParentContainer(childSubExams)) {
            return;
        }
        if (activeTab == TAB_SYLLABUS) {
            if (!topicsLoadedOnce && !topicsLoading && hasTopicsRight()) {
                loadExamTopicsSilently();
            }
        } else if (activeTab == TAB_SETTINGS) {
            if (!freshnessRequested && hasFreshnessRight()) {
                loadExamFreshnessSilently();
            }
            if (!healthRequested && hasExamHealthRight()) {
                loadExamHealthSilently();
            }
        }
    }

    private void notifyParentAndReload() {
        healthRequested = false;
        freshnessRequested = false;
        topicsLoadedOnce = false;
        repo.invalidateCache();
        reloadCatalog();
        if (onExamMutated != null) {
            onExamMutated.run();
        }
    }

    private void setupSwipeTabsPager(@NonNull Context context, @NonNull EveAdminUiChrome.Chrome setupChrome) {
        Theme.ResourcesProvider rp = getResourceProvider();
        lastActionBarBottomPx = EveAdminUiChrome.resolveTabbedActionBarBottomPx(simpleActionBar, 0);

        setupChrome.setManageFadeExternally(true);
        final int initialTopPadding = EveAdminUiChrome.computeTabbedListTopPaddingPx(lastActionBarBottomPx, true);
        final String[] tabTitles = new String[]{"Tests", "Syllabus", "Settings"};
        for (int i = 0; i < 3; i++) {
            final int tabIndex = i;
            UniversalRecyclerView pageList = EveAdminUiChrome.createCleanListView(
                    context,
                    getCurrentAccount(),
                    getClassGuid(),
                    (items, adapter) -> fillLeafTabItems(tabIndex, items, adapter),
                    this::onClick,
                    null,
                    rp);
            pageList.setCaptureSectionsDecoratorAllowed(true);
            if (pageList.adapter != null) {
                pageList.adapter.setApplyBackground(false);
                pageList.adapter.setHideAllDividers(true);
            }
            pageList.setSections();
            pageList.setSectionsDrawBackground(true);
            pageList.setClipToPadding(false);
            EveAdminUiChrome.applyTabbedPageListInsets(pageList, initialTopPadding, lastNavBarInsetPx);
            pageList.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, rp));
            EveAdminUiChrome.configureSmoothItemAnimator(pageList);
            tabListViews[i] = pageList;
        }

        viewPager = new ViewPagerFixed(context, rp) {
            @Override
            protected void onTabPageSelected(int position) {
                onLeafTabChanged(position);
            }

            @Override
            protected void onTabScrollEnd(int position) {
                onLeafTabChanged(position);
            }
        };
        viewPager.setAdapter(new ViewPagerFixed.Adapter() {
            @Override
            public int getItemCount() {
                return 3;
            }

            @Override
            public int getItemId(int position) {
                return position;
            }

            @Override
            public int getItemViewType(int position) {
                return position;
            }

            @Override
            public boolean hasStableId() {
                return true;
            }

            @Override
            public CharSequence getItemTitle(int position) {
                return (position >= 0 && position < tabTitles.length) ? tabTitles[position] : "";
            }

            @Override
            public View createView(int viewType) {
                if (viewType >= 0 && viewType < tabListViews.length && tabListViews[viewType] != null) {
                    return tabListViews[viewType];
                }
                return tabListViews[0];
            }

            @Override
            public void bindView(View view, int position, int viewType) {
                if (position >= 0 && position < tabListViews.length && tabListViews[position] != null
                        && tabListViews[position].adapter != null) {
                    tabListViews[position].adapter.update(false);
                }
            }
        });

        tabsContainer = new FrameLayout(context);
        tabsContainer.setClickable(true);

        // Selector type 3 = upstream Telegram animated sliding underline tab indicator (no grey box highlight)
        tabsView = viewPager.createTabsView(true, 3);
        tabsView.tabMarginDp = 12;
        EveAdminUiChrome.configureTransparentTabSelector(tabsView);
        tabsContainer.addView(tabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        boolean tabsInitiallyVisible = tabsContainer.getVisibility() == View.VISIBLE;
        EveAdminUiChrome.applyFloatingTabbedBackdrop(
                setupChrome.actionBarFadeView, tabsContainer,
                Theme.key_windowBackgroundGray, rp, lastActionBarBottomPx, tabsInitiallyVisible);

        int fadeInsertIdx = setupChrome.rootView.indexOfChild(setupChrome.actionBarFadeView);
        if (fadeInsertIdx < 0) {
            fadeInsertIdx = simpleActionBar != null
                    ? setupChrome.rootView.indexOfChild(simpleActionBar)
                    : setupChrome.rootView.getChildCount();
        }
        if (fadeInsertIdx < 0) {
            fadeInsertIdx = setupChrome.rootView.getChildCount();
        }

        FrameLayout.LayoutParams pagerLp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL);
        pagerLp.topMargin = EveAdminUiChrome.computeTabbedPagerTopMarginPx(lastActionBarBottomPx, true);
        setupChrome.rootView.addView(viewPager, fadeInsertIdx, pagerLp);

        int tabsInsertIdx = setupChrome.rootView.indexOfChild(setupChrome.actionBarFadeView) + 1;
        if (tabsInsertIdx <= 0 || tabsInsertIdx > setupChrome.rootView.getChildCount()) {
            tabsInsertIdx = setupChrome.rootView.getChildCount();
        }
        FrameLayout.LayoutParams tabsLp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, EveAdminUiChrome.TABS_BAR_HEIGHT_DP, Gravity.TOP);
        tabsLp.topMargin = lastActionBarBottomPx;
        setupChrome.rootView.addView(tabsContainer, tabsInsertIdx, tabsLp);

        if (activeTab > TAB_TESTS && activeTab <= TAB_SETTINGS) {
            viewPager.setPosition(activeTab);
        }

        if (simpleActionBar != null) {
            simpleActionBar.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                int topY = EveAdminUiChrome.resolveTabbedActionBarBottomPx(simpleActionBar, 0);
                if (topY != lastActionBarBottomPx) {
                    lastActionBarBottomPx = topY;
                    applyTabsAndPagerTopMargins();
                }
            });
        }
        setupChrome.rootView.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(v);
            if (rootInsets == null) {
                return;
            }
            Insets navInsets = AndroidUtilities.getDefaultWindowInsets(rootInsets, false);
            int navTop = navInsets != null ? Math.max(0, navInsets.top) : 0;
            int navBottom = navInsets != null ? Math.max(0, navInsets.bottom) : 0;
            int topY = EveAdminUiChrome.resolveTabbedActionBarBottomPx(simpleActionBar, navTop);
            if (navBottom != lastNavBarInsetPx || topY != lastActionBarBottomPx) {
                lastNavBarInsetPx = navBottom;
                lastActionBarBottomPx = topY;
                applyTabsAndPagerTopMargins();
            }
        });
    }

    private void applyTabsAndPagerTopMargins() {
        boolean tabsVisible = tabsContainer != null && tabsContainer.getVisibility() == View.VISIBLE;
        int pagerTopMargin = EveAdminUiChrome.computeTabbedPagerTopMarginPx(lastActionBarBottomPx, tabsVisible);
        if (tabsContainer != null && tabsContainer.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams tabsLp = (FrameLayout.LayoutParams) tabsContainer.getLayoutParams();
            if (tabsLp.topMargin != lastActionBarBottomPx) {
                tabsLp.topMargin = lastActionBarBottomPx;
                if (!tabsContainer.isInLayout()) {
                    tabsContainer.setLayoutParams(tabsLp);
                } else {
                    tabsContainer.post(() -> {
                        if (tabsContainer != null && tabsContainer.getParent() != null) {
                            tabsContainer.requestLayout();
                        }
                    });
                }
            }
        }
        if (viewPager != null && viewPager.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams pagerLp = (FrameLayout.LayoutParams) viewPager.getLayoutParams();
            if (pagerLp.topMargin != pagerTopMargin) {
                pagerLp.topMargin = pagerTopMargin;
                if (!viewPager.isInLayout()) {
                    viewPager.setLayoutParams(pagerLp);
                } else {
                    viewPager.post(() -> {
                        if (viewPager != null && viewPager.getParent() != null) {
                            viewPager.requestLayout();
                        }
                    });
                }
            }
        }
        EveAdminUiChrome.applyFloatingTabbedBackdrop(
                chrome != null ? chrome.actionBarFadeView : null, tabsContainer,
                Theme.key_windowBackgroundGray, getResourceProvider(), lastActionBarBottomPx, tabsVisible);
        int topPadding = EveAdminUiChrome.computeTabbedListTopPaddingPx(lastActionBarBottomPx, tabsVisible);
        for (UniversalRecyclerView lv : tabListViews) {
            EveAdminUiChrome.applyTabbedPageListInsets(lv, topPadding, lastNavBarInsetPx);
        }
    }

    private void onLeafTabChanged(int position) {
        if (position < TAB_TESTS || position > TAB_SETTINGS) {
            return;
        }
        if (activeTab != position) {
            activeTab = position;
            loadActiveTabSecondaryDataIfNeeded();
            if (tabListViews[position] != null && tabListViews[position].adapter != null) {
                tabListViews[position].adapter.update(false);
            }
        }
    }

    private void updateTabsThemeColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        int pageBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        boolean tabsVisible = tabsContainer != null && tabsContainer.getVisibility() == View.VISIBLE;
        EveAdminUiChrome.applyFloatingTabbedBackdrop(
                chrome != null ? chrome.actionBarFadeView : null, tabsContainer,
                Theme.key_windowBackgroundGray, rp, lastActionBarBottomPx, tabsVisible);
        if (tabsView != null) {
            EveAdminUiChrome.configureTransparentTabSelector(tabsView);
            tabsView.updateColors();
        }
        for (UniversalRecyclerView lv : tabListViews) {
            if (lv != null) {
                lv.setBackgroundColor(pageBg);
                lv.invalidate();
            }
        }
    }

    private void fillLeafTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asSpace(dp(8)));
        if (exam == null) {
            return;
        }
        childSubExams = computeChildSubExams();
        ExamTestCountSummary testSummary = computeExamTestSummary(exam.id, childSubExams, allTests);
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
        addTopHeaderAndStatus(items);
        if (tabIndex == TAB_TESTS) {
            EveAdminExamDetailTestsTabHelper.fill(
                    items, exam, allTests, testSummary, loadingCatalog,
                    hasManageExamsRight(), hasSyllabusPdfRight(), hasGeneratedTestsRight(), hasQuestionBankRight());
        } else if (tabIndex == TAB_SYLLABUS) {
            EveAdminExamDetailSyllabusTabHelper.fill(
                    items, exam, allTests, examTopics, buildSyllabusSummary(),
                    topicsLoading, ingestPdfBusy,
                    hasManageExamsRight(), hasSyllabusPdfRight(), hasIngestSyllabusRight(), hasTopicsRight());
        } else {
            EveAdminExamDetailSettingsTabHelper.fill(
                    items, exam, allTests, healthSummary, freshnessSummary,
                    hasManageExamsRight(), hasExamInsightsRight(), hasExamHealthRight(), hasFreshnessRight());
        }
    }

    private void syncParentOrLeafTabsChrome() {
        childSubExams = computeChildSubExams();
        boolean parentContainer = isParentContainer(childSubExams);
        if (tabsContainer != null) {
            tabsContainer.setVisibility(parentContainer ? View.GONE : View.VISIBLE);
        }
        if (viewPager != null) {
            viewPager.setVisibility(parentContainer ? View.GONE : View.VISIBLE);
        }
        if (listView != null) {
            listView.setVisibility(parentContainer ? View.VISIBLE : View.GONE);
        }
        if (chrome != null) {
            chrome.setExtraTopInsetPx(0);
            chrome.setManageFadeExternally(!parentContainer);
        }
        applyTabsAndPagerTopMargins();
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
                        if (!isParentContainer(childSubExams) && activeTab == TAB_SYLLABUS) {
                            updateList();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        topicsLoading = false;
                        if (!isParentContainer(childSubExams) && activeTab == TAB_SYLLABUS) {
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
                        if (!isParentContainer(childSubExams) && activeTab == TAB_SETTINGS) {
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
                        if (!isParentContainer(childSubExams) && activeTab == TAB_SETTINGS) {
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
        return formatHealthCardLine(exam, health, Collections.emptyList(), nowUtcMs);
    }

    @NonNull
    public static String formatHealthCardLine(
            @NonNull EveAdminModels.AdminExamItem exam,
            @Nullable EveAdminModels.ExamHealthSummary health,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> allTests,
            long nowUtcMs) {
        int bank = health != null ? health.bankSize : Math.max(0, exam.bankQuestionCount);
        int covered = health != null ? health.coveredTopics : 0;
        int totalTopics = health != null ? health.totalTopics : Math.max(0, exam.topicCount);
        String weak = health != null && !TextUtils.isEmpty(health.weakestTopicTitle)
                ? (health.weakestTopicTitle + " (" + Math.round(health.weakestTopicAvgPct) + "%)")
                : "\u2014";
        long lastUploadMs = health != null ? health.lastTestUploadAtMs : 0L;
        int pendingCount = health != null ? health.pendingReviewCount : 0;
        if (allTests != null && !allTests.isEmpty() && (lastUploadMs <= 0L || health == null)) {
            int computedPending = 0;
            for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
                if (t == null || !exam.id.equals(t.examId)) continue;
                if (t.generatedAtMs > lastUploadMs) lastUploadMs = t.generatedAtMs;
                if (EveAdminGeneratedTestsReviewFragment.classifyReviewTab(t)
                        == EveAdminGeneratedTestsReviewFragment.TAB_PENDING) {
                    computedPending++;
                }
            }
            if (health == null) {
                pendingCount = computedPending;
            }
        }
        String uploadStr = lastUploadMs > 0L ? EveAdminUiChrome.formatDateTime(lastUploadMs) : "Never";
        return String.format(Locale.US,
                "Bank: %d Qs \u2022 Topics: %d/%d \u2022 Weakest: %s \u2022 Last upload: %s \u2022 Pending: %d",
                bank, covered, totalTopics, weak, uploadStr, pendingCount);
    }

    private void updateList() {
        syncParentOrLeafTabsChrome();
        boolean animate = EveAdminUiChrome.shouldAnimateListUpdates(this);
        if (isParentContainer(childSubExams)) {
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(animate);
            }
        } else {
            for (int i = 0; i < tabListViews.length; i++) {
                UniversalRecyclerView lv = tabListViews[i];
                if (lv != null && lv.adapter != null) {
                    lv.adapter.update(animate && i == activeTab);
                }
            }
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
        boolean hasName = exam != null && !TextUtils.isEmpty(exam.syllabusFileName);
        boolean hasUrl = exam != null && !TextUtils.isEmpty(exam.syllabusUrl);
        if (!hasName && !hasUrl) {
            return "No syllabus PDF attached";
        }
        String label = hasName ? exam.syllabusFileName.trim() : deriveSyllabusLabelFromUrl(exam.syllabusUrl);
        StringBuilder sb = new StringBuilder(label);
        if (exam.syllabusSizeBytes > 0L) {
            sb.append(" \u2022 ").append(AndroidUtilities.formatFileSize(exam.syllabusSizeBytes));
        }
        if (exam.syllabusUploadedAtMs > 0L) {
            sb.append(" \u2022 ").append(EveAdminUiChrome.formatDateTime(exam.syllabusUploadedAtMs));
        }
        return sb.toString();
    }

    private static String deriveSyllabusLabelFromUrl(@Nullable String rawUrl) {
        if (TextUtils.isEmpty(rawUrl)) {
            return "Syllabus PDF attached";
        }
        String clean = rawUrl.trim();
        int qIdx = clean.indexOf('?');
        if (qIdx >= 0) {
            clean = clean.substring(0, qIdx);
        }
        int slash = clean.lastIndexOf('/');
        String tail = slash >= 0 ? clean.substring(slash + 1) : clean;
        if (!tail.isEmpty() && tail.toLowerCase(Locale.US).endsWith(".pdf")) {
            return tail;
        }
        return "Syllabus PDF attached";
    }

    private void addTopHeaderAndStatus(ArrayList<UItem> items) {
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
                        formatExamStatusBadge(exam.publishMode),
                        resolveExamStatusBadgeStyle(exam.publishMode))));
        if (hasManageExamsRight()) {
            String norm = EveAdminDialogUi.normalizePublishMode(exam.publishMode);
            int iconBgTop;
            int iconBgBottom;
            int iconRes;
            if ("archived".equals(norm)) {
                iconBgTop = IconBackgroundColors.GRAY.top;
                iconBgBottom = IconBackgroundColors.GRAY.bottom;
                iconRes = R.drawable.msg_archive;
            } else if ("paused".equals(norm)) {
                iconBgTop = IconBackgroundColors.ORANGE.top;
                iconBgBottom = IconBackgroundColors.ORANGE.bottom;
                iconRes = R.drawable.msg_block;
            } else if ("draft".equals(norm)) {
                iconBgTop = IconBackgroundColors.PURPLE.top;
                iconBgBottom = IconBackgroundColors.PURPLE.bottom;
                iconRes = R.drawable.msg_edit;
            } else {
                iconBgTop = IconBackgroundColors.GREEN.top;
                iconBgBottom = IconBackgroundColors.GREEN.bottom;
                iconRes = R.drawable.msg_select;
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EXAM_STATUS,
                    iconBgTop, iconBgBottom,
                    iconRes,
                    "Status",
                    buildStatusRowSubtitle(exam.publishMode),
                    EveAdminDialogUi.formatPublishModeLabel(exam.publishMode)));
        }
        items.add(UItem.asShadow(null));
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
            addTopHeaderAndStatus(items);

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
                                resolveSubExamStatusBadge(sub, subTests),
                                resolveSubExamStatusBadgeStyle(sub))));
            }
            if (subExamReorderMode && adapter != null) {
                adapter.reorderSectionEnd();
            }
            if (childSubExams.size() > 1 && hasManageExamsRight()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_REORDER_SUB_EXAMS,
                        subExamReorderMode ? IconBackgroundColors.BLUE.top : IconBackgroundColors.GRAY.top,
                        subExamReorderMode ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.GRAY.bottom,
                        subExamReorderMode ? R.drawable.ic_ab_done : R.drawable.msg_list,
                        subExamReorderMode ? "Done Reordering Sub-Exams" : "Reorder Sub-Exams",
                        subExamReorderMode ? "Hold & drag sub-exams above to change order" : "Arrange display order of sub-exams",
                        subExamReorderMode ? "Done" : "Drag"));
            }
            if (hasManageExamsRight()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_ADD_SUB_EXAM,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_add,
                        "Add Sub-Exam",
                        "Create a sub-exam under this exam",
                        null));
            }
            items.add(UItem.asShadow(null));

            ArrayList<UItem> commonRows = new ArrayList<>();
            if (hasManageExamsRight()) {
                commonRows.add(SettingsActivity.SettingCell.Factory.of(
                        ID_EDIT_SETTINGS,
                        IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                        R.drawable.msg_settings,
                        "Exam Settings",
                        buildExamSettingsSummary(exam),
                        "Edit"));
            }
            if (hasSyllabusPdfRight()) {
                commonRows.add(SettingsActivity.SettingCell.Factory.of(
                        ID_SYLLABUS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_folders,
                        "Common Syllabus PDF",
                        buildSyllabusSummary(),
                        null));
            }
            if (hasManageExamsRight()) {
                boolean hasLbOverride = exam.leaderboardTheme != null && exam.leaderboardTheme.hasCustomIcons();
                commonRows.add(SettingsActivity.SettingCell.Factory.of(
                        ID_LEADERBOARD_APPEARANCE,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_palette,
                        "Leaderboard Appearance",
                        hasLbOverride ? "Custom podium icons active for this exam" : "Inheriting global leaderboard appearance",
                        hasLbOverride ? "Custom" : "Global"));
            }
            if (hasExamInsightsRight()) {
                commonRows.add(SettingsActivity.SettingCell.Factory.of(
                        ID_EXAM_INSIGHTS,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_stats,
                        "Exam Insights",
                        "Attempts, scores & weak topics across sub-exams",
                        null));
            }
            if (testSummary.directTests > 0 && hasGeneratedTestsRight()) {
                commonRows.add(SettingsActivity.SettingCell.Factory.of(
                        ID_LEGACY_DIRECT_TESTS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_list,
                        "Legacy Direct Tests (" + testSummary.directTests + ")",
                        "Existing direct tests on this parent container",
                        "Legacy"));
            }
            if (!commonRows.isEmpty()) {
                items.add(UItem.asHeader("Common Settings"));
                items.addAll(commonRows);
                items.add(UItem.asShadow(null));
            }
            return;
        }

        // Leaf Exam / Sub-Exam: 3 Clean Telegram Pill Tabs (Tests | Syllabus | Settings)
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

        addTopHeaderAndStatus(items);

        if (activeTab == TAB_TESTS) {
            EveAdminExamDetailTestsTabHelper.fill(
                    items, exam, allTests, testSummary, loadingCatalog,
                    hasManageExamsRight(), hasSyllabusPdfRight(), hasGeneratedTestsRight(), hasQuestionBankRight());
        } else if (activeTab == TAB_SYLLABUS) {
            EveAdminExamDetailSyllabusTabHelper.fill(
                    items, exam, allTests, examTopics, buildSyllabusSummary(),
                    topicsLoading, ingestPdfBusy,
                    hasManageExamsRight(), hasSyllabusPdfRight(), hasIngestSyllabusRight(), hasTopicsRight());
        } else {
            EveAdminExamDetailSettingsTabHelper.fill(
                    items, exam, allTests, healthSummary, freshnessSummary,
                    hasManageExamsRight(), hasExamInsightsRight(), hasExamHealthRight(), hasFreshnessRight());
        }
    }

    @NonNull
    public static List<String> buildMissingSetupLabels(
            @NonNull ReadinessStatus readiness,
            boolean canManageExams,
            boolean canSyllabus,
            boolean canGenTests) {
        List<String> missing = new ArrayList<>();
        if (!readiness.hasAvatar && canManageExams) {
            missing.add("Exam Photo");
        }
        if (!readiness.hasSyllabus && (canSyllabus || canManageExams)) {
            missing.add("Syllabus");
        }
        if (!readiness.hasTests && canGenTests) {
            missing.add("Mock Test");
        }
        if (!readiness.hasPrompt && canManageExams) {
            missing.add("AI Prompt");
        }
        return missing;
    }

    @NonNull
    public static String buildCompactSetupSubtitle(
            @NonNull ReadinessStatus readiness,
            boolean canManageExams,
            boolean canSyllabus,
            boolean canGenTests) {
        List<String> missing = buildMissingSetupLabels(readiness, canManageExams, canSyllabus, canGenTests);
        if (missing.isEmpty()) {
            return "";
        }
        if (missing.size() == 1) {
            return "Next: Add " + missing.get(0);
        }
        return "Missing: " + TextUtils.join(", ", missing);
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
                if (hasManageExamsRight()) {
                    showAvatarPickerDialog();
                }
                break;
            case ID_EXAM_STATUS:
                if (hasManageExamsRight()) {
                    openStatusPickerDialog();
                }
                break;
            case ID_SETUP_READINESS:
                openSetupReadinessChooser();
                break;
            case ID_CREATE_WITH_GEMINI:
                if (hasGeneratedTestsRight()) {
                    EveAdminExamPromptFragment.showCreateTestWithGeminiSheet(
                            this, exam.id, exam.examName, exam.officialSyllabusUrl);
                }
                break;
            case ID_GENERATE_TEST:
                if (hasManageExamsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, new EveAdminExamPromptFragment(exam, allExams, this::notifyParentAndReload));
                }
                break;
            case ID_LEGACY_DIRECT_TESTS:
                if (hasGeneratedTestsRight()) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(exam));
                }
                break;
            case ID_FULL_MOCKS_ROW:
                if (hasGeneratedTestsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, new EveAdminGeneratedTestsFragment(exam, EveAdminGeneratedTestsFragment.KIND_FULL));
                }
                break;
            case ID_TOPIC_TESTS_ROW:
                if (hasGeneratedTestsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, new EveAdminGeneratedTestsFragment(exam, EveAdminGeneratedTestsFragment.KIND_TOPIC));
                }
                break;
            case ID_PYQ_TESTS_ROW:
                if (hasGeneratedTestsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, new EveAdminGeneratedTestsFragment(exam, EveAdminGeneratedTestsFragment.KIND_PYQ));
                }
                break;
            case ID_PENDING_REVIEW_ROW:
                if (hasGeneratedTestsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this,
                            new EveAdminGeneratedTestsReviewFragment(
                                    EveAdminGeneratedTestsReviewFragment.TAB_PENDING,
                                    exam.id,
                                    exam.examName));
                }
                break;
            case ID_QUESTION_BANK:
                if (hasQuestionBankRight()) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionsFragment(exam));
                }
                break;
            case ID_TOPICS_HUB:
                if (hasTopicsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, new EveAdminExamTopicsFragment(exam, allTests, this::notifyParentAndReload));
                }
                break;
            case ID_EDIT_SYLLABUS_OUTLINE:
                if (hasManageExamsRight()) {
                    showEditSyllabusOutlineDialog();
                }
                break;
            case ID_AI_FETCH_SYLLABUS:
                if (hasManageExamsRight()) {
                    showAiSyllabusFetchSheet();
                }
                break;
            case ID_OFFICIAL_SYLLABUS_URL:
                if (hasManageExamsRight()) {
                    EveAdminExamPromptFragment.showEditOfficialSyllabusUrlDialog(this, exam, updated -> {
                        exam = updated;
                        updateList();
                        notifyParentAndReload();
                    });
                }
                break;
            case ID_INGEST_SYLLABUS_PDF:
                if (hasIngestSyllabusRight()) {
                    ingestSyllabusPdfNow();
                }
                break;
            case ID_QUESTION_FRESHNESS:
                if (hasFreshnessRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, new EveAdminQuestionFreshnessFragment(exam));
                }
                break;
            case ID_HEALTH_CARD:
                if (hasExamHealthRight()) {
                    showExamHealthDialog();
                }
                break;
            case ID_SYLLABUS:
                if (hasSyllabusPdfRight()) {
                    showSyllabusActions();
                }
                break;
            case ID_EDIT_SETTINGS:
                if (hasManageExamsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, EveAdminExamEditorFragment.forEditExam(exam, this::notifyParentAndReload));
                }
                break;
            case ID_EXAM_INSIGHTS:
                if (hasExamInsightsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this,
                            new EveAdminExamAnalyticsFragment(exam));
                }
                break;
            case ID_LEADERBOARD_APPEARANCE:
                if (hasManageExamsRight()) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminLeaderboardThemeFragment(exam, this::notifyParentAndReload));
                }
                break;
            case ID_REORDER_SUB_EXAMS:
                if (hasManageExamsRight()) {
                    toggleSubExamReorderMode(!subExamReorderMode);
                }
                break;
            case ID_ADD_SUB_EXAM:
                if (hasManageExamsRight()) {
                    EveAdminUiChrome.safePresentFragment(
                            this, EveAdminExamEditorFragment.forCreateSubExam(exam, this::notifyParentAndReload));
                }
                break;
            default:
                if (!subExamReorderMode && item.id >= BASE_SUB_EXAM_ID) {
                    int idx = item.id - BASE_SUB_EXAM_ID;
                    if (idx >= 0 && idx < childSubExams.size()) {
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(
                                childSubExams.get(idx), allTests, this::notifyParentAndReload, overrideAdminProfile));
                    }
                }
                break;
        }
    }

    private void openSetupReadinessChooser() {
        if (destroyed || exam == null) return;
        ExamTestCountSummary testSummary = computeExamTestSummary(exam.id, childSubExams, allTests);
        ReadinessStatus readiness = computeReadinessStatus(exam, testSummary.directTests);
        List<CharSequence> labels = new ArrayList<>();
        List<Integer> icons = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        if (!readiness.hasAvatar && hasManageExamsRight()) {
            labels.add("Add Exam Photo or Emoji");
            icons.add(R.drawable.msg_photos);
            actions.add(this::showAvatarPickerDialog);
        }
        if (!readiness.hasSyllabus && (hasSyllabusPdfRight() || hasManageExamsRight())) {
            labels.add("Attach Syllabus");
            icons.add(R.drawable.msg_folders);
            actions.add(() -> {
                if (hasSyllabusPdfRight()) {
                    showSyllabusActions();
                } else {
                    EveAdminExamPromptFragment.showEditOfficialSyllabusUrlDialog(this, exam, updated -> {
                        exam = updated;
                        updateList();
                        notifyParentAndReload();
                    });
                }
            });
        }
        if (!readiness.hasTests && hasGeneratedTestsRight()) {
            labels.add("Create First Mock Test");
            icons.add(R.drawable.msg_list);
            actions.add(() -> EveAdminExamPromptFragment.showCreateTestWithGeminiSheet(
                    this, exam.id, exam.examName, exam.officialSyllabusUrl));
        }
        if (!readiness.hasPrompt && hasManageExamsRight()) {
            labels.add("Set AI Generation Prompt");
            icons.add(R.drawable.msg_bot);
            actions.add(() -> EveAdminUiChrome.safePresentFragment(
                    this, new EveAdminExamPromptFragment(exam, allExams, this::notifyParentAndReload)));
        }

        if (actions.isEmpty()) {
            return;
        }
        if (actions.size() == 1) {
            actions.get(0).run();
            return;
        }
        int[] iconArr = new int[icons.size()];
        for (int i = 0; i < icons.size(); i++) {
            iconArr[i] = icons.get(i);
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Complete Exam Setup (" + readiness.completedCount() + "/4)",
                labels.toArray(new CharSequence[0]),
                iconArr,
                which -> {
                    if (which >= 0 && which < actions.size()) {
                        actions.get(which).run();
                    }
                });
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

    private void syncOverflowMenuItems() {
        if (moreMenuItem == null) {
            return;
        }
        if (exam == null) {
            moreMenuItem.setVisibility(View.GONE);
            return;
        }
        moreMenuItem.setVisibility(View.VISIBLE);
        boolean canManage = hasManageExamsRight();
        if (cloneMenuItem != null) {
            cloneMenuItem.setVisibility(canManage ? View.VISIBLE : View.GONE);
        }
        if (addSubExamMenuItem != null) {
            boolean showAddSubInMenu = canManage && exam.parentExamId.trim().isEmpty() && childSubExams.isEmpty();
            addSubExamMenuItem.setVisibility(showAddSubInMenu ? View.VISIBLE : View.GONE);
        }
        boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
        if (togglePublishSubItem != null) {
            togglePublishSubItem.setVisibility(canManage ? View.VISIBLE : View.GONE);
            togglePublishSubItem.setTextAndIcon(
                    canPublish ? "Publish Live" : "Pause Exam",
                    canPublish ? R.drawable.msg_select : R.drawable.msg_block
            );
        }
        if (archiveSubItem != null) {
            archiveSubItem.setVisibility(canManage ? View.VISIBLE : View.GONE);
            archiveSubItem.setTextAndIcon(
                    exam.isArchived() ? "Restore from Archive" : "Archive Exam",
                    R.drawable.msg_archive
            );
        }
        if (deleteSubItem != null) {
            deleteSubItem.setVisibility(canManage ? View.VISIBLE : View.GONE);
        }
    }

    private void openStudentPreview() {
        if (destroyed || exam == null) {
            return;
        }
        double totalMarks = exam.markingRules != null ? exam.markingRules.totalMarks : Math.max(1, exam.questionCount);
        double mpq = exam.markingRules != null ? exam.markingRules.marksPerQuestion() : 1.0;
        boolean omrEnabled = exam.markingRules != null && exam.markingRules.omrFifthOptionEnabled;
        String blankText = exam.markingRules != null ? exam.markingRules.blankPenaltyText : "0";
        double dqPct = exam.markingRules != null ? exam.markingRules.disqualifyBlankPct : 10.0;
        int extraMinE = exam.markingRules != null ? exam.markingRules.extraMinutesForE : 0;
        EveExamModels.ExamSummary summary = new EveExamModels.ExamSummary(
                exam.id, exam.examName, exam.timeLimitMinutes, exam.category,
                exam.questionCount, exam.testNumber, exam.negativeMarkingText,
                exam.parentExamId, exam.publishMode, exam.lastGenerationTimeMs,
                Math.max(0, exam.liveTestCount), exam.testNumber, 0,
                false, exam.avatarUrl, exam.avatarEmoji, exam.avatarColor,
                exam.syllabusUrl, exam.syllabusFileName, exam.cutoffs, exam.autoGenCount, exam.aiLanguage,
                Math.max(0, exam.totalTestCount), Math.max(0, exam.subExamCount),
                exam.accessRule, exam.freeMockLimit, exam.targetExamDate,
                exam.enableFullTests, exam.enableTopicTests, exam.enablePyqTests, exam.enableLeaderboard,
                exam.cutoffMode, exam.officialCutoffYear, exam.officialCutoffs, exam.autoCutoffMinSample,
                totalMarks, mpq, omrEnabled, blankText, dqPct, extraMinE);
        EveAdminUiChrome.safePresentFragment(this, new EveExamTestsFragment(summary));
    }

    private void openStatusPickerDialog() {
        Activity act = getParentActivity();
        if (act == null || exam == null || !hasManageExamsRight()) return;
        final String[] modes = new String[] { "live", "paused", "draft", "archived" };
        final CharSequence[] labels = new CharSequence[] {
                "Live (Visible to students)",
                "Paused (Hidden from students)",
                "Draft (Hidden from students)",
                "Archived (Hidden from students)"
        };
        final int[] icons = new int[] {
                R.drawable.msg_select,
                R.drawable.msg_block,
                R.drawable.msg_edit,
                R.drawable.msg_archive
        };
        EveAdminDialogUi.showIconActionSheet(this, "Exam Status", labels, icons, which -> {
            if (which < 0 || which >= modes.length) return;
            requestPublishModeChange(modes[which]);
        });
    }

    private void requestPublishModeChange(@NonNull String targetMode) {
        if (destroyed || exam == null || !hasManageExamsRight()) return;
        String currentNorm = EveAdminDialogUi.normalizePublishMode(exam.publishMode);
        String targetNorm = EveAdminDialogUi.normalizePublishMode(targetMode);
        if (currentNorm.equals(targetNorm)) {
            return;
        }
        if (!shouldConfirmStatusHiding(currentNorm, targetNorm)) {
            updatePublishMode(targetNorm);
            return;
        }
        Activity act = getParentActivity();
        if (act == null) return;
        String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName);
        String targetLabel = EveAdminDialogUi.formatPublishModeLabel(targetNorm);
        AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Hide Exam from Students?")
                .setMessage("Setting \"" + plainName + "\" to " + targetLabel
                        + " will hide it from students (including any sub-exams). Existing student attempts and results will keep working.")
                .setPositiveButton("Set to " + targetLabel, (d, w) -> updatePublishMode(targetNorm))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if ("archived".equals(targetNorm)) {
            builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        }
        showDialog(builder.create());
    }

    private void updatePublishMode(String mode) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                exam = exam.withExtendedSettings(
                        exam.examName, exam.category, exam.timeLimitMinutes, exam.questionCount,
                        exam.negativeMarkingText, mode, exam.cutoffs, exam.autoGenerationEnabled,
                        exam.autoGenTime, exam.aiLanguage);
                EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, exam.examName, buildSubtitle());
                updateList();
                BulletinFactory.of(EveAdminExamDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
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
            repo.updateExam(token, exam.id, exam.examName, exam.category, exam.timeLimitMinutes,
                    exam.questionCount, exam.negativeMarkingText, mode);
            repo.postSuccess(cb, "Exam set to " + EveAdminDialogUi.formatPublishModeLabel(mode));
        });
    }

    private void showExamHealthDialog() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        int bank = healthSummary != null ? healthSummary.bankSize : Math.max(0, exam.bankQuestionCount);
        int covered = healthSummary != null ? healthSummary.coveredTopics : 0;
        int totalTopics = healthSummary != null ? healthSummary.totalTopics : Math.max(0, exam.topicCount);
        int covPct = healthSummary != null ? healthSummary.topicCoveragePct : 0;
        String weakest = healthSummary != null && !TextUtils.isEmpty(healthSummary.weakestTopicTitle)
                ? (healthSummary.weakestTopicTitle + " (" + Math.round(healthSummary.weakestTopicAvgPct)
                        + "% across " + healthSummary.weakestTopicAttempts + " attempts)")
                : "No attempt data yet";
        long lastUploadMs = healthSummary != null ? healthSummary.lastTestUploadAtMs : 0L;
        int pendingCount = healthSummary != null ? healthSummary.pendingReviewCount : 0;
        if (lastUploadMs <= 0L || healthSummary == null) {
            int computedPending = 0;
            for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
                if (t == null || !exam.id.equals(t.examId)) continue;
                if (t.generatedAtMs > lastUploadMs) lastUploadMs = t.generatedAtMs;
                if (EveAdminGeneratedTestsReviewFragment.classifyReviewTab(t)
                        == EveAdminGeneratedTestsReviewFragment.TAB_PENDING) {
                    computedPending++;
                }
            }
            if (healthSummary == null) pendingCount = computedPending;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("Question Bank: ").append(bank).append(" Qs\n")
                .append("Topic Coverage: ").append(covered).append("/").append(totalTopics)
                .append(" (").append(covPct).append("%)\n")
                .append("Weakest Topic: ").append(weakest).append("\n")
                .append("Last Test Upload: ").append(lastUploadMs > 0L ? EveAdminUiChrome.formatDateTime(lastUploadMs) : "Never").append("\n")
                .append("Pending Review: ").append(pendingCount);
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Exam Health")
                .setMessage(msg.toString())
                .setPositiveButton(LocaleController.getString(R.string.Close), null)
                .setNeutralButton("Refresh", (d, w) -> {
                    healthRequested = false;
                    loadExamHealthSilently();
                })
                .create());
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
        String label = EveAdminModels.formatDifficultyLabel(rawDifficulty);
        return !label.isEmpty() ? label : "Mixed";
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

    private void showSyllabusActions() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        boolean hasSyllabus = org.telegram.ui.eve.exams.EvePdfHelper.isValidStoredSyllabusPdfRef(exam.syllabusUrl);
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
            if (hasSyllabusPdfRight()) {
                addSyllabusSheetRow(act, rp, container, sheet, "Replace PDF", R.drawable.msg_folders, false,
                        this::launchSyllabusPdfPicker);
            }
            addSyllabusSheetRow(act, rp, container, sheet, "Copy Syllabus Link", R.drawable.msg_copy, false,
                    this::copySyllabusLinkToClipboard);
            if (!childSubExams.isEmpty() && hasSyllabusPdfRight()) {
                addSyllabusSheetRow(act, rp, container, sheet, "Share Syllabus to Sub-Exams", R.drawable.msg_share, false,
                        this::shareSyllabusToSubExamsNow);
            }
            if (hasSyllabusPdfRight()) {
                addSyllabusSheetRow(act, rp, container, sheet, "Reassign to Another Exam", R.drawable.msg_forward, false,
                        this::promptReassignSyllabus);
                addSyllabusSheetRow(act, rp, container, sheet, "Remove Syllabus", R.drawable.msg_delete, true,
                        this::removeSyllabusNow);
            }
        } else if (hasSyllabusPdfRight()) {
            addSyllabusSheetRow(act, rp, container, sheet, "Upload Syllabus PDF (<= 18 MB)", R.drawable.msg_folders, false,
                    this::launchSyllabusPdfPicker);
        }
        showDialog(sheet);
    }

    public static String formatOfficialSyllabusSubtitle(@Nullable EveAdminModels.AdminExamItem item) {
        if (item == null) {
            return EveAdminExamPromptFragment.formatOfficialSyllabusSubtitle("", "", 0L);
        }
        return EveAdminExamPromptFragment.formatOfficialSyllabusSubtitle(
                item.officialSyllabusUrl, item.syllabusHash, item.syllabusCheckedAtMs);
    }

    private void showEditSyllabusOutlineDialog() {
        Activity act = getParentActivity();
        if (act == null || exam == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(12), dp(20), dp(8));

        TextView hintTv = new TextView(act);
        hintTv.setText("Review or edit syllabus text (max 4000 chars):");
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
        if (exam == null) return;
        promptSafeDeleteExam(
                this,
                repo,
                exam,
                childSubExams != null ? childSubExams.size() : 0,
                () -> destroyed,
                () -> {
                    if (onExamMutated != null) {
                        onExamMutated.run();
                    }
                    finishFragment();
                });
    }

    public static void promptSafeDeleteExam(
            @NonNull BaseFragment fragment,
            @NonNull EveAdminRepository repo,
            @NonNull EveAdminModels.AdminExamItem exam,
            int fallbackSubExamCount,
            @NonNull BooleanSupplier isDestroyed,
            @NonNull Runnable onDeleted) {
        if (fragment == null || repo == null || exam == null) return;
        final boolean fallbackLive = !exam.isPaused() && !exam.isDraft() && !exam.isArchived();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                showDeleteExamConfirmDialog(
                        fragment,
                        repo,
                        exam,
                        data != null ? data.optInt("attemptCount", 0) : 0,
                        data != null ? data.optInt("testCount", 0) : 0,
                        data != null ? data.optInt("questionCount", 0) : 0,
                        data != null ? data.optInt("subExams", fallbackSubExamCount) : fallbackSubExamCount,
                        data != null ? data.optBoolean("isLive", fallbackLive) : fallbackLive,
                        isDestroyed,
                        onDeleted);
            }

            @Override
            public void onError(String message, int httpStatus) {
                EveErrorReporter.reportAsyncFailure("EveAdminExamDetailFragment", "fetchExamDeletionInfo", message, httpStatus);
                showDeleteExamConfirmDialog(
                        fragment,
                        repo,
                        exam,
                        0,
                        0,
                        0,
                        fallbackSubExamCount,
                        fallbackLive,
                        isDestroyed,
                        onDeleted);
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchExamDeletionInfo(token, exam.id)));
    }

    private static void showDeleteExamConfirmDialog(
            @NonNull BaseFragment fragment,
            @NonNull EveAdminRepository repo,
            @NonNull EveAdminModels.AdminExamItem exam,
            int attempts,
            int tests,
            int questions,
            int subExams,
            boolean isLive,
            @NonNull BooleanSupplier isDestroyed,
            @NonNull Runnable onDeleted) {
        Activity act = fragment.getParentActivity();
        if (act == null || isDestroyed.getAsBoolean()) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        String safeName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).trim();

        // Hard-block permanent deletion whenever student attempts already exist.
        if (attempts > 0) {
            StringBuilder blockedMsg = new StringBuilder();
            blockedMsg.append("Permanent deletion is blocked because \"").append(safeName).append("\" already has ")
                    .append(attempts).append(" recorded student attempt(s). Preserving it protects historical scores and OMR snapshots.\n\n")
                    .append("\u2022 Generated tests: ").append(tests).append("\n")
                    .append("\u2022 Question bank items: ").append(questions);
            if (subExams > 0) {
                blockedMsg.append("\n\u2022 Sub-exams: ").append(subExams);
            }
            blockedMsg.append("\n\nChoose Soft-Delete (Move to Trash) or Archive to hide it cleanly from students.");
            AlertDialog blockedDlg = new AlertDialog.Builder(act, rp)
                    .setTitle("Permanent Delete Blocked")
                    .setMessage(blockedMsg.toString())
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .setNeutralButton("Archive", (d, w) ->
                            executeSoftDeleteOrArchive(fragment, repo, exam, false, isDestroyed, onDeleted))
                    .setPositiveButton("Soft-Delete", (d, w) ->
                            executeSoftDeleteOrArchive(fragment, repo, exam, true, isDestroyed, onDeleted))
                    .makeRed(AlertDialog.BUTTON_POSITIVE)
                    .create();
            fragment.showDialog(blockedDlg);
            return;
        }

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
                .append("\u2022 Student attempts: 0\n")
                .append("\u2022 Syllabus PDF: ").append(!TextUtils.isEmpty(exam.syllabusFileName) ? exam.syllabusFileName : "None");
        if (subExams > 0) {
            msg.append("\n\u2022 Sub-exams: ").append(subExams);
        }
        msg.append("\n\nType the exact exam name below to delete forever, or choose Soft-Delete:\n\"").append(safeName).append("\"");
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
                .setTitle("Delete Exam?")
                .setView(container)
                .setPositiveButton("Delete Forever", (d, w) ->
                        executeSafeDeleteExam(fragment, repo, exam, isDestroyed, onDeleted))
                .setNeutralButton("Soft-Delete", (d, w) ->
                        executeSoftDeleteOrArchive(fragment, repo, exam, true, isDestroyed, onDeleted))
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
        fragment.showDialog(dialog);
    }

    private static void executeSoftDeleteOrArchive(
            @NonNull BaseFragment fragment,
            @NonNull EveAdminRepository repo,
            @NonNull EveAdminModels.AdminExamItem exam,
            boolean isSoftDelete,
            @NonNull BooleanSupplier isDestroyed,
            @NonNull Runnable onDeleted) {
        final String previousMode = !TextUtils.isEmpty(exam.publishMode) ? exam.publishMode.trim() : "live";
        final String actionMsg = isSoftDelete ? "Moved to trash" : "Exam archived";
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void unused) {
                if (isDestroyed.getAsBoolean()) return;
                repo.invalidateCache();
                if (!(fragment instanceof EveAdminExamDetailFragment) && BulletinFactory.canShowBulletin(fragment)) {
                    BulletinFactory.of(fragment)
                            .createUndoBulletin(actionMsg,
                                    () -> {
                                        EveAdminRepository.ResultCallback<Void> rCb = new EveAdminRepository.ResultCallback<Void>() {
                                            @Override
                                            public void onSuccess(Void v) {
                                                repo.invalidateCache();
                                                if (!isDestroyed.getAsBoolean() && BulletinFactory.canShowBulletin(fragment)) {
                                                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Exam restored").show();
                                                }
                                                onDeleted.run();
                                            }

                                            @Override
                                            public void onError(String message, int httpStatus) {
                                                if (!isDestroyed.getAsBoolean() && BulletinFactory.canShowBulletin(fragment)) {
                                                    BulletinFactory.of(fragment).createErrorBulletin(message != null ? message : "Restore failed.").show();
                                                }
                                            }
                                        };
                                        repo.runWithAdminToken(rCb, token -> {
                                            repo.exams.restoreExam(token, exam.id, previousMode);
                                            repo.postSuccess(rCb, null);
                                        });
                                    },
                                    () -> {})
                            .show();
                } else if (BulletinFactory.canShowBulletin(fragment)) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.ic_delete, actionMsg).show();
                }
                onDeleted.run();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (isDestroyed.getAsBoolean()) return;
                BulletinFactory.of(fragment).createErrorBulletin(message != null ? message : "Operation failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            if (isSoftDelete) {
                repo.exams.softDeleteExam(token, exam.id);
            } else {
                repo.exams.archiveExam(token, exam.id);
            }
            repo.postSuccess(cb, null);
        });
    }

    private static void executeSafeDeleteExam(
            @NonNull BaseFragment fragment,
            @NonNull EveAdminRepository repo,
            @NonNull EveAdminModels.AdminExamItem exam,
            @NonNull BooleanSupplier isDestroyed,
            @NonNull Runnable onDeleted) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (isDestroyed.getAsBoolean()) return;
                repo.invalidateCache();
                org.telegram.ui.eve.exams.EveExamRepository.getInstance().loadExams(true);
                BulletinFactory.of(fragment)
                        .createSimpleBulletin(R.raw.ic_delete,
                                "Deleted " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName)).show();
                onDeleted.run();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (isDestroyed.getAsBoolean()) return;
                BulletinFactory.of(fragment)
                        .createErrorBulletin(message != null ? message : "Delete failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.deleteExam(token, exam.id);
            repo.postSuccess(cb, null);
        });
    }

    private void showAvatarPickerDialog() {
        if (avatarPicker == null || exam == null) return;
        java.util.ArrayList<EveTelegramAvatarPicker.ExtraSheetAction> extras = new java.util.ArrayList<>();
        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(exam.avatarEmoji);
        if (animSpec != null) {
            boolean animOn = animSpec.isAnimationEnabled();
            extras.add(new EveTelegramAvatarPicker.ExtraSheetAction(
                    "Animate DP: " + (animOn ? "ON" : "OFF"),
                    R.drawable.msg_gif,
                    () -> {
                        String nextDesc = EveAnimatedEmojiHelper.withAvatarPlaybackMode(
                                exam.avatarEmoji,
                                animOn ? EveAnimatedEmojiHelper.PLAYBACK_OFF : EveAnimatedEmojiHelper.PLAYBACK_LOOP);
                        if (!TextUtils.isEmpty(nextDesc)) {
                            saveExamAvatarPlayback(nextDesc);
                        }
                    }));
            if (animOn) {
                extras.add(new EveTelegramAvatarPicker.ExtraSheetAction(
                        "Animation Playback: " + EveAnimatedEmojiHelper.getPlaybackModeLabel(animSpec.playbackMode),
                        R.drawable.msg_emoji_activities,
                        () -> EveAdminDialogUi.showAvatarPlaybackPickerDialog(this, exam.avatarEmoji, this::saveExamAvatarPlayback)));
            }
        }
        avatarPicker.open(exam.hasCustomAvatar(), extras, null);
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

    // ---------- Pack 8B: Official Syllabus Auto-Downloader (AI) ----------

    private void dismissAiSyllabusProgress() {
        if (aiSyllabusProgressDialog != null) {
            try {
                aiSyllabusProgressDialog.dismiss();
            } catch (Throwable ignored) {
            }
            aiSyllabusProgressDialog = null;
        }
    }

    private void showAiSyllabusFetchSheet() {
        Activity act = getParentActivity();
        if (act == null || aiSyllabusBusy) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
        builder.setTitle("Fetch Official Syllabus (AI)", true);
        CharSequence[] items = new CharSequence[] {
                "Find Official Syllabus (Search)",
                "Paste Official URL (.gov.in / board)",
                "Pick Local Notification PDF (max 5 MB)"
        };
        int[] icons = new int[] {
                R.drawable.msg_search,
                R.drawable.msg_link,
                R.drawable.msg_folders
        };
        builder.setItems(items, icons, (dialog, which) -> {
            if (which == 0) {
                JSONObject payload = new JSONObject();
                try {
                    payload.put("examId", exam.id);
                    payload.put("mode", "search");
                } catch (Exception ignored) {
                }
                runAiSyllabusFetch(payload, null, "Searching official syllabus for " + exam.examName + "...");
            } else if (which == 1) {
                showAiSyllabusUrlInputDialog();
            } else if (which == 2) {
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/pdf");
                startActivityForResult(Intent.createChooser(intent, "Select Official Syllabus PDF (max 5 MB)"), REQ_PICK_AI_SYLLABUS_PDF);
            }
        });
        showDialog(builder.create());
    }

    private void showAiSyllabusUrlInputDialog() {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));

        EditTextBoldCursor et = new EditTextBoldCursor(act);
        et.setHint("https://rpsc.rajasthan.gov.in/...pdf");
        if (!TextUtils.isEmpty(exam.officialSyllabusUrl)) {
            et.setText(exam.officialSyllabusUrl);
        }
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        et.setCursorColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        et.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        new AlertDialog.Builder(act, rp)
                .setTitle("Paste Official Syllabus URL")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Fetch Preview", (d, w) -> {
                    String u = et.getText() != null ? et.getText().toString().trim() : "";
                    if (!u.toLowerCase(Locale.US).startsWith("https://")) {
                        BulletinFactory.of(this).createErrorBulletin("Enter an official https:// URL.").show();
                        return;
                    }
                    JSONObject payload = new JSONObject();
                    try {
                        payload.put("examId", exam.id);
                        payload.put("mode", "url");
                        payload.put("officialUrl", u);
                    } catch (Exception ignored) {
                    }
                    runAiSyllabusFetch(payload, null, "Fetching official syllabus...");
                })
                .show();
    }

    private void handlePickedAiSyllabusPdf(@NonNull android.net.Uri uri) {
        Activity act = getParentActivity();
        if (act == null) return;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                byte[] bytes = EveAdminExamPromptFragment.readUriBytes(act, uri, MAX_AI_SYLLABUS_PDF_BYTES);
                String name = EveAdminExamPromptFragment.resolveFileName(act, uri);
                if (bytes == null || bytes.length == 0) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!destroyed && BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin("PDF could not be read or exceeds 5 MB.").show();
                        }
                    });
                    return;
                }
                if (bytes.length < 5
                        || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F' || bytes[4] != '-') {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!destroyed && BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin("Selected file is not a valid PDF (%PDF- header missing).").show();
                        }
                    });
                    return;
                }
                String base64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                String safeName = TextUtils.isEmpty(name) ? "official-syllabus.pdf" : name;
                JSONObject payload = new JSONObject();
                payload.put("examId", exam.id);
                payload.put("mode", "pdf");
                payload.put("pdfBase64", base64);
                payload.put("fileName", safeName);
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed) {
                        runAiSyllabusFetch(payload, base64, "Analyzing " + safeName + "...");
                    }
                });
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && BulletinFactory.canShowBulletin(this)) {
                        BulletinFactory.of(this).createErrorBulletin("Failed to read PDF: " + t.getMessage()).show();
                    }
                });
            }
        });
    }

    private void runAiSyllabusFetch(@NonNull JSONObject payload, @Nullable String localPdfBase64, @NonNull String message) {
        Activity act = getParentActivity();
        if (act == null || aiSyllabusBusy) return;
        aiSyllabusBusy = true;
        dismissAiSyllabusProgress();
        aiSyllabusProgressDialog = new AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER);
        aiSyllabusProgressDialog.setMessage(message);
        aiSyllabusProgressDialog.setCanCancel(false);
        aiSyllabusProgressDialog.show();

        EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusFetchResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusFetchResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiSyllabusFetchResult result) {
                        aiSyllabusBusy = false;
                        dismissAiSyllabusProgress();
                        if (destroyed || result == null) return;
                        showAiSyllabusReviewDialog(result, localPdfBase64);
                    }

                    @Override
                    public void onError(String err, int httpStatus) {
                        aiSyllabusBusy = false;
                        dismissAiSyllabusProgress();
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminExamDetailFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(err) ? err : "Syllabus fetch failed.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiSyllabusFetchResult res = repo.exams.fetchOfficialSyllabusWithAi(token, payload);
            repo.postSuccess(cb, res);
        });
    }

    private void showAiSyllabusReviewDialog(
            @NonNull EveAdminModels.AiSyllabusFetchResult result,
            @Nullable String localPdfBase64) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        ScrollView scroll = new ScrollView(act);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(8), dp(18), dp(8));
        scroll.addView(body);

        // Verification badge
        TextView badge = new TextView(act);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        badge.setTypeface(AndroidUtilities.bold());
        badge.setPadding(dp(10), dp(6), dp(10), dp(6));
        if (result.isVerified) {
            badge.setText("\u2713 Verified Official");
            badge.setTextColor(green);
            badge.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(green, 0.14f)));
        } else {
            badge.setText("\u26a0 Unverified — Review Carefully");
            badge.setTextColor(orange);
            badge.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.14f)));
        }
        body.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        if (result.alreadyAttached) {
            TextView dup = new TextView(act);
            dup.setText("\u2713 Already attached (identical SHA-256 hash — no duplicate upload)");
            dup.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            dup.setTypeface(AndroidUtilities.bold());
            dup.setTextColor(green);
            dup.setPadding(dp(10), dp(7), dp(10), dp(7));
            dup.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(green, 0.12f)));
            body.addView(dup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }
        if (result.scannedOrGarbled) {
            TextView scanWarn = new TextView(act);
            scanWarn.setText("\u26a0 Scanned or legacy-font PDF detected — review extracted text carefully.");
            scanWarn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            scanWarn.setTextColor(orange);
            scanWarn.setPadding(dp(10), dp(7), dp(10), dp(7));
            scanWarn.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.12f)));
            body.addView(scanWarn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }
        if (!result.verificationWarning.isEmpty()) {
            TextView warn = new TextView(act);
            warn.setText(result.verificationWarning);
            warn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            warn.setTextColor(orange);
            body.addView(warn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        if (!result.groundingUnavailable && !result.syllabusOutline.isEmpty()) {
            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.setBackground(Theme.createRoundRectDrawable(dp(10), grayBg));

            String sizeKb = result.fileSizeBytes > 0 ? ((result.fileSizeBytes / 1024) + " KB") : "—";
            String meta = (result.fileName.isEmpty() ? "official-syllabus.pdf" : result.fileName)
                    + " \u00b7 " + sizeKb
                    + " \u00b7 " + result.units.size() + " units"
                    + (result.officialYear > 0 ? (" \u00b7 " + result.officialYear) : "");
            TextView metaTv = new TextView(act);
            metaTv.setText(meta);
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            metaTv.setTypeface(AndroidUtilities.bold());
            metaTv.setTextColor(black);
            card.addView(metaTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            String preview = result.syllabusOutline.length() > 900
                    ? result.syllabusOutline.substring(0, 900) + "..."
                    : result.syllabusOutline;
            TextView outlineTv = new TextView(act);
            outlineTv.setText(preview);
            outlineTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            outlineTv.setTextColor(black);
            card.addView(outlineTv);
            body.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        for (String u : result.sourceUrls) {
            if (!u.startsWith("https://") && !u.startsWith("http://")) continue;
            TextView link = new TextView(act);
            link.setText(u);
            link.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            link.setTextColor(accent);
            link.setPadding(0, dp(3), 0, dp(3));
            link.setOnClickListener(v -> Browser.openUrl(act, u));
            body.addView(link);
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(act, rp)
                .setTitle("Official Syllabus Review")
                .setView(scroll)
                .setNegativeButton("Close", null);
        if (!result.groundingUnavailable && !result.syllabusOutline.isEmpty()) {
            builder.setPositiveButton(
                    result.alreadyAttached ? "Generate Topics (AI)" : "1-Tap Attach Syllabus",
                    (d, w) -> {
                        if (result.alreadyAttached) {
                            EveAdminExamTopicsFragment frag = new EveAdminExamTopicsFragment(exam, allTests, this::notifyParentAndReload);
                            frag.requestAutoAiTopicsOnOpen();
                            EveAdminUiChrome.safePresentFragment(this, frag);
                        } else {
                            commitAiSyllabusAttach(result, localPdfBase64);
                        }
                    });
        }
        builder.show();
    }

    private void commitAiSyllabusAttach(
            @NonNull EveAdminModels.AiSyllabusFetchResult preview,
            @Nullable String localPdfBase64) {
        Activity act = getParentActivity();
        if (act == null || aiSyllabusBusy) return;
        aiSyllabusBusy = true;
        dismissAiSyllabusProgress();
        aiSyllabusProgressDialog = new AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER);
        aiSyllabusProgressDialog.setMessage("Attaching syllabus to Media Vault...");
        aiSyllabusProgressDialog.setCanCancel(false);
        aiSyllabusProgressDialog.show();

        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", exam.id);
            if (!preview.officialSyllabusUrl.isEmpty()) payload.put("officialSyllabusUrl", preview.officialSyllabusUrl);
            payload.put("syllabusOutline", preview.syllabusOutline);
            if (!preview.syllabusHash.isEmpty()) payload.put("syllabusHash", preview.syllabusHash);
            if (!preview.fileName.isEmpty()) payload.put("fileName", preview.fileName);
            if (!TextUtils.isEmpty(localPdfBase64)) payload.put("pdfBase64", localPdfBase64);
        } catch (Exception ignored) {
        }

        EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusAttachResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusAttachResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiSyllabusAttachResult attached) {
                        aiSyllabusBusy = false;
                        dismissAiSyllabusProgress();
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminExamDetailFragment.this)
                                .createSimpleBulletin(R.raw.contact_check,
                                        attached != null && attached.uploadedNewPdf
                                                ? "Syllabus PDF uploaded to Vault!"
                                                : "Syllabus outline updated!").show();
                        notifyParentAndReload();
                        if (hasTopicsRight()) {
                            new AlertDialog.Builder(act, getResourceProvider())
                                    .setTitle("Generate Weighted Topics?")
                                    .setMessage("Official syllabus is attached. Generate 8–18 weighted topic clusters with AI now?")
                                    .setNegativeButton("Later", null)
                                    .setPositiveButton("Generate Topics (AI)", (d, w) -> {
                                        EveAdminExamTopicsFragment frag = new EveAdminExamTopicsFragment(exam, allTests, EveAdminExamDetailFragment.this::notifyParentAndReload);
                                        frag.requestAutoAiTopicsOnOpen();
                                        EveAdminUiChrome.safePresentFragment(EveAdminExamDetailFragment.this, frag);
                                    })
                                    .show();
                        }
                    }

                    @Override
                    public void onError(String err, int httpStatus) {
                        aiSyllabusBusy = false;
                        dismissAiSyllabusProgress();
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminExamDetailFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to attach syllabus.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiSyllabusAttachResult res = repo.exams.attachOfficialSyllabusWithAi(token, exam.id, payload);
            repo.postSuccess(cb, res);
        });
    }
}
