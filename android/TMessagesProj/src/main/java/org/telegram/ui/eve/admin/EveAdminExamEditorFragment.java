package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EvePdfHelper;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-screen Telegram-native Exam & Sub-Exam Editor (Pack 5A Full Parity).
 * Supports Create Exam, Edit Exam, Create Sub-Exam (inheriting all parent defaults),
 * and Clone Exam with:
 * - Inline DP / Telegram Emoji Avatar picker (works during both Create and Edit)
 * - Exact Rational Marking + OMR 5th-Option Engine (omr_fifth_option_*) & Live Simulator
 * - Collapsible Sections Builder (optional), Syllabus PDF/URL/Outline, Optional Target Exam Date
 * - Access Rules (free | premium | first_n_free) & Independent Module Toggles
 * - Extensible Keyed Cutoffs (Off | Manual | Smart Auto) + Optional Official PY Cutoffs + Year
 * - Hard Blocker vs Option-A Soft Publish Readiness Confirmation + Local Draft Persistence
 */
public class EveAdminExamEditorFragment extends BaseFragment {

    public static final int MODE_CREATE_EXAM = 0;
    public static final int MODE_EDIT_EXAM = 1;
    public static final int MODE_CREATE_SUB_EXAM = 2;
    public static final int MODE_CLONE_EXAM = 3;

    private static final int MENU_SAVE = 1;
    private static final int MENU_MORE = 2;
    private static final int MENU_EXTRACT_URL = 3;
    private static final int MENU_EXTRACT_PDF = 4;
    private static final int MENU_RECHECK_SYLLABUS = 5;
    private static final int REQ_PICK_SYLLABUS_PDF = 6402;
    private static final int REQ_PICK_AI_PDF = 6403;
    private static final int MAX_SYLLABUS_PDF_BYTES = EvePdfHelper.OFFICIAL_MAX_PDF_BYTES;
    private static final int MAX_AI_PDF_BYTES = 5 * 1024 * 1024;

    private static final int ID_CLEAR_BUNDLE = 106;
    private static final int ID_IDENTITY_CARD = 101;
    private static final int ID_PICK_AVATAR = 102;
    private static final int ID_RULES_CARD = 103;
    private static final int ID_LIVE_SIMULATOR_CARD = 104;

    private static final int ID_SECTION_TOGGLE = 200;
    private static final int ID_SECTION_ADD = 201;
    private static final int ID_SECTION_ROW_BASE = 220;

    private static final int ID_SYLLABUS_TOGGLE = 300;
    private static final int ID_SYLLABUS_PDF = 301;
    private static final int ID_TARGET_DATE = 302;
    private static final int ID_SYLLABUS_CARD = 303;
    private static final int ID_OPEN_OFFICIAL_SITE = 304;

    private static final int ID_PUBLISH_MODE = 400;
    private static final int ID_LANGUAGE_MODE = 401;
    private static final int ID_ACCESS_RULE = 402;
    private static final int ID_FREE_LIMIT_CARD = 403;
    private static final int ID_MOD_FULL = 410;
    private static final int ID_MOD_TOPIC = 411;
    private static final int ID_MOD_PYQ = 412;
    private static final int ID_MOD_LEADERBOARD = 413;

    private static final int ID_CUTOFF_MODE = 501;
    private static final int ID_CUTOFF_CARD = 502;
    private static final int ID_CUTOFF_ADD_CAT = 503;
    private static final int ID_OFFICIAL_CUTOFFS_TOGGLE = 504;
    private static final int ID_OFFICIAL_CUTOFFS_CARD = 505;

    private static final int ID_PROMPT_TOGGLE = 600;
    private static final int ID_PROMPT_CARD = 601;

    private static final String[] NEG_PRESETS = new String[] { "0", "1/3", "0.25", "1/5", "0.5", "Custom" };
    private static final String[] BLANK_PRESETS = new String[] { "0", "1/3", "0.25", "1/5", "Custom" };
    private static final String[] CUTOFF_CATS = new String[] {
            "General", "EWS", "OBC (NCL)", "MBC (NCL)", "SC", "ST", "PwD"
    };

    public static final class ExamFormValidation {
        public String nameError = "";
        public String minutesError = "";
        public String countError = "";
        public String negError = "";
        public String cutoffError = "";

        public boolean isValid() {
            return nameError.isEmpty()
                    && minutesError.isEmpty()
                    && countError.isEmpty()
                    && negError.isEmpty()
                    && cutoffError.isEmpty();
        }

        @NonNull
        public String firstSummary() {
            for (String e : new String[] { nameError, minutesError, countError, negError, cutoffError }) {
                if (!e.isEmpty()) {
                    return e;
                }
            }
            return "";
        }
    }

    public static EveAdminExamEditorFragment forCreateExam(@Nullable Runnable onSaved) {
        return new EveAdminExamEditorFragment(MODE_CREATE_EXAM, null, null, onSaved);
    }

    public static EveAdminExamEditorFragment forEditExam(
            @NonNull EveAdminModels.AdminExamItem existing,
            @Nullable Runnable onSaved) {
        return new EveAdminExamEditorFragment(MODE_EDIT_EXAM, existing, null, onSaved);
    }

    public static EveAdminExamEditorFragment forCreateSubExam(
            @NonNull EveAdminModels.AdminExamItem parentExam,
            @Nullable Runnable onCreated) {
        return new EveAdminExamEditorFragment(MODE_CREATE_SUB_EXAM, null, parentExam, onCreated);
    }

    public static EveAdminExamEditorFragment forCloneExam(
            @NonNull EveAdminModels.AdminExamItem sourceExam,
            @Nullable Runnable onCreated) {
        return new EveAdminExamEditorFragment(MODE_CLONE_EXAM, sourceExam, null, onCreated);
    }

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final int mode;
    @Nullable private final EveAdminModels.AdminExamItem existing;
    @Nullable private final EveAdminModels.AdminExamItem parentExam;
    @Nullable private final Runnable onSaved;

    private UniversalRecyclerView listView;
    @Nullable private EveAdminUiChrome.DoneButtonHandle doneButton;
    @Nullable private EveTelegramAvatarPicker avatarPicker;

    private final List<EveAdminModels.PresetSubExamBlueprint> activeBundleSubExams = new ArrayList<>();
    private boolean aiLookupInFlight = false;
    @Nullable private AlertDialog aiProgressDialog;

    // Pack 8C / EVE-4B Batch 2.0: Live autocomplete state (uses EveExamDiscoveryCoordinator debounce constants)
    private static final int SUGGEST_MIN_CHARS = 2;
    private static final int SUGGEST_MAX_CHARS = 80;
    @Nullable private ImageView suggestClearBtn;
    @Nullable private RadialProgressView suggestProgressView;
    @Nullable private LinearLayout aiFillBannerContainer;
    @Nullable private TextView aiFillBannerTextView;
    @Nullable private TextView aiFillBannerExtraView;
    @Nullable private TextView suggestStatusView;
    @Nullable private LinearLayout suggestionsContainer;
    @Nullable private Runnable pendingSuggestRunnable;
    private int suggestRequestSeq = 0;
    @Nullable private Runnable pendingOnlineSearchRunnable;
    private int onlineSearchRequestSeq = 0;
    private boolean onlineSearchHasRenderedResults = false;
    @Nullable private EveAdminModels.StagedSyllabusResult pendingReviewResult;
    @Nullable private EveAdminExamEditorHelper.CallbackSnapshot pendingReviewSnap;
    private boolean reopenReviewAfterPreview = false;
    private int renderedExamCardCount = 0;
    private String lastRenderedCatalogQuery = "";
    private String lastSuggestDiagnostics = "";
    private boolean suppressSuggestSearch = false;

    // Identity + Avatar
    private LinearLayout identityCard;
    @Nullable private BackupImageView avatarPreviewView;
    @Nullable private AvatarDrawable avatarDrawable;
    @Nullable private TextView avatarHintView;
    private OutlineTextContainerView nameOutline;
    private EditTextEmoji nameInput;
    private TextView nameErrorView;
    @Nullable private OutlineTextContainerView categoryOutline;
    @Nullable private EditTextBoldCursor categoryInput;

    // Marking Rules & OMR 5th-Option
    private LinearLayout rulesCard;
    private OutlineTextContainerView minutesOutline;
    private EditTextBoldCursor minutesInput;
    private TextView minutesErrorView;
    private OutlineTextContainerView countOutline;
    private EditTextBoldCursor countInput;
    private TextView countErrorView;
    private OutlineTextContainerView totalMarksOutline;
    private EditTextBoldCursor totalMarksInput;
    private TextView totalMarksErrorView;

    private TextView negLabelView;
    private final TextView[] negChipViews = new TextView[NEG_PRESETS.length];
    private OutlineTextContainerView customNegOutline;
    private EditTextBoldCursor customNegInput;
    private TextView negErrorView;

    private TextView omrToggleTitleView;
    private org.telegram.ui.Cells.TextCheckCell omrToggleCell;
    private LinearLayout omrContainer;
    private TextView blankLabelView;
    private final TextView[] blankChipViews = new TextView[BLANK_PRESETS.length];
    private OutlineTextContainerView customBlankOutline;
    private EditTextBoldCursor customBlankInput;
    private OutlineTextContainerView disqualifyPctOutline;
    private EditTextBoldCursor disqualifyPctInput;
    private OutlineTextContainerView extraMinutesOutline;
    private EditTextBoldCursor extraMinutesInput;
    private TextView omrErrorView;

    @Nullable private LinearLayout liveSummaryCard;
    @Nullable private TextView liveSummaryTitleView;
    @Nullable private TextView liveSummaryTextView;

    // Syllabus + Target Date
    @Nullable private LinearLayout syllabusCard;
    @Nullable private OutlineTextContainerView syllabusUrlOutline;
    @Nullable private EditTextBoldCursor syllabusUrlInput;
    @Nullable private OutlineTextContainerView syllabusOutlineBox;
    @Nullable private EditTextBoldCursor syllabusOutlineInput;

    // Access / Free mock limit
    @Nullable private LinearLayout freeLimitCard;
    @Nullable private OutlineTextContainerView freeLimitOutline;
    @Nullable private EditTextBoldCursor freeLimitInput;

    // Cutoffs (Manual + Auto + Official PY)
    private final List<String> cutoffCategories = new ArrayList<>();
    @Nullable private LinearLayout cutoffsCard;
    private final Map<String, OutlineTextContainerView> manualCutoffOutlines = new LinkedHashMap<>();
    private final Map<String, EditTextBoldCursor> manualCutoffInputs = new LinkedHashMap<>();
    @Nullable private OutlineTextContainerView minSampleOutline;
    @Nullable private EditTextBoldCursor minSampleInput;
    @Nullable private TextView cutoffErrorView;
    @Nullable private TextView cutoffSanityHintView;

    @Nullable private LinearLayout officialCutoffsCard;
    @Nullable private OutlineTextContainerView officialYearOutline;
    @Nullable private EditTextBoldCursor officialYearInput;
    private final Map<String, OutlineTextContainerView> officialCutoffOutlines = new LinkedHashMap<>();
    private final Map<String, EditTextBoldCursor> officialCutoffInputs = new LinkedHashMap<>();
    @Nullable private TextView officialCutoffErrorView;

    // Generation Prompt Notes (always non-null after createView for reflection compatibility)
    @Nullable private LinearLayout promptCard;
    @Nullable private OutlineTextContainerView promptOutline;
    @Nullable private EditTextBoldCursor promptInput;

    // Form State (preserving reflected field names: initialName, selectedLanguage, selectedNeg)
    private String initialName = "";
    private String initialCategory = "";
    // R9: Neutral empty defaults on fresh create (hint-only until verified extraction or manual entry).
    private String initialMinutes = "";
    private String initialCount = "";
    private String initialTotalMarks = "";
    private String initialNeg = "";
    private String selectedNeg = "";
    private boolean customNegVisible = false;

    private boolean omrFifthOptionEnabled = false;
    private String initialBlank = "0";
    private String selectedBlank = "0";
    private boolean customBlankVisible = false;
    private String initialDisqualifyPct = "10";
    private String initialExtraMinE = "0";

    private String initialPublishMode = "live";
    private String selectedPublishMode = "live";
    private String initialLanguage = "bilingual";
    private String selectedLanguage = "bilingual";

    private String accessRule = "free";
    private String initialFreeLimit = "2";
    private boolean enableFullTests = true;
    private boolean enableTopicTests = true;
    private boolean enablePyqTests = true;
    private boolean enableLeaderboard = true;

    private String targetExamDate = "";
    private String initialSyllabusUrl = "";
    private String initialSyllabusFileName = "";
    private String initialSyllabusOutline = "";
    private boolean clearPendingSyllabus = false;

    // Pack 10A: Locked official identity (separated from editable short display name)
    private boolean linkedExamActive = false;
    private String linkedOfficialName = "";
    private String linkedConductingBoard = "";
    private boolean linkedOfficialVerified = false;
    private String linkedVerificationStatus = "unverified";
    private String linkedCaptureMethod = "";
    private String aiFillBannerBoard = "";
    @Nullable private String aiFillBannerDuplicateName;
    private boolean aiFillBannerOptionEAdvisory = false;
    @Nullable private LinearLayout linkedCredentialBar;
    @Nullable private TextView linkedCredentialTextView;
    @Nullable private TextView linkedCredentialSwitchBtn;

    // Pack 10A: Option E auto extra-time tracking (OFF state excludes extra minutes)
    private int baseTimeLimitMinutes = 60;
    private int omrExtraMinutesValue = 10;
    private boolean suppressTimeSync = false;
    @Nullable private TextView omrTimeBreakdownView;

    // Pack 10A/19: Pre-create official syllabus PDF auto-staging & honest provenance tracking
    private int stagedPdfSeq = 0;
    private int aiPdfPickSeq = 0;
    private final java.util.concurrent.atomic.AtomicReference<EvePdfHelper.StreamReadHandle> activeDeviceFallbackHandle =
            new java.util.concurrent.atomic.AtomicReference<>();
    private boolean stagingSyllabusBusy = false;
    private String stagedInFlightKey = "";
    private String stagedAttachedScopeKey = "";
    private String stagedSyllabusUrl = "";
    private String stagedSyllabusFileName = "";
    private String stagedOfficialSyllabusUrl = "";
    private long stagedSyllabusSizeBytes = 0L;
    private String stagedSyllabusSha256 = "";
    private String stagedVerificationStatus = "unverified";
    private String stagedCaptureMethod = "";
    private String stagedSyllabusPageRange = "";
    private String stagedFailureReason = "";
    private String stagedSyllabusStatusNote = "";
    private String stagedDocType = "";
    private String stagedPage1Heading = "";
    private String stagedMirrorSourceUrl = "";
    private String stagedGateRejectReason = "";
    private String stagedDiscoveryStatus = "";
    private String stagedExamIdentityStatus = "unavailable";
    private String stagedDocumentStatus = "unavailable";
    private String stagedMetadataStatus = "unavailable";
    private String stagedActionableState = "";
    private String stagedDocumentId = "";
    private String stagedSourceKind = "";
    private String lastRenderedOnlineQuery = "";
    private String stagedRecommendedPortalUrl = "";
    private String selectedDepartment = "";
    private String selectedPost = "";
    private String selectedLevel = "";
    private String selectedSubject = "";
    private String selectedPaper = "";
    private String selectedStage = "";
    private String selectedPaperRole = "";
    private String selectedSectionLabel = "";
    private int selectedOfficialYear = 0;
    private final List<String> availableDiscoveryPapers = new ArrayList<>();
    private final List<String> availableDiscoverySubjects = new ArrayList<>();
    private final List<EveAdminModels.AiExamSubPaper> availablePaperCandidates = new ArrayList<>();
    @Nullable private EveAdminModels.AiExamLookupResult lastMultiPaperLookupResult;
    private final int boundAccount = UserConfig.selectedAccount;
    private final long boundAccountGeneration = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getAccountGeneration(boundAccount);
    private final String boundOwnerUid = resolveCurrentOwnerUid();
    private int selectionGeneration = 0;
    private int lookupSeq = 0;
    private int metaLoadSeq = 0;
    private String inFlightSuggestQuery = "";
    private int inFlightSuggestOwnerSeq = -1;
    private int inFlightSuggestSeq = -1;
    private String lastCompletedSuggestQuery = "";
    private long lastCompletedSuggestAtMs = 0L;
    @Nullable private EveAdminModels.AiExamSuggestResult lastCompletedSuggestResult;
    @Nullable private EveAdminModels.AiExamSuggestResult lastOfflineCatalogResult;
    private String lastOfflineCatalogOwnerUid = "";
    private int lastOfflineCatalogAccount = -1;
    private boolean negativeMarkUnresolved = false;
    private final Map<String, String> fieldOwners = new LinkedHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong draftMutationSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private boolean recheckSyllabusBusy = false;
    private final List<String> stagedSourceUrls = new ArrayList<>();
    @Nullable private String pendingDeviceFallbackOfficialUrl;
    @Nullable private byte[] pendingDeviceFallbackPdfBytes;
    @Nullable private EveAdminModels.ExtractedWrittenCredentials stagedExtractedCredentials;
    private final List<String> stagedCredentialConflicts = new ArrayList<>();
    @Nullable private java.io.File cachedStagedPdfFile;
    @Nullable private LinearLayout stagedPdfBar;
    @Nullable private ImageView stagedPdfCheckIcon;
    @Nullable private LinearLayout stagedPdfActionRow;
    @Nullable private RadialProgressView stagedPdfSpinner;
    @Nullable private TextView stagedPdfStatusView;
    @Nullable private TextView stagedPdfViewBtn;
    @Nullable private TextView stagedPdfRemoveBtn;
    @Nullable private TextView stagedPdfChangePaperBtn;
    @Nullable private TextView stagedPdfChangeSubjectBtn;
    private boolean lastTopSyllabusBarVisible = false;
    private boolean viewingStagedPdf = false;
    private String lastAutoFilledName = "";
    private String lastAutoFilledPrompt = "";
    private String lastAutoFilledOutline = "";

    private String avatarUrl = "";
    private String avatarEmoji = "";
    private int avatarColor = -1;
    @Nullable private byte[] pendingAvatarBytes;
    @Nullable private Bitmap cachedAvatarPreviewBitmap;
    private String pendingAvatarMime = "image/jpeg";
    private String pendingAvatarEmojiDescriptor = "";
    private boolean pendingAvatarRemoved = false;
    private int avatarDecodeSeq = 0;
    @Nullable private Runnable saveTimeoutRunnable;
    private int saveAttemptSeq = 0;

    private final List<EveAdminModels.ExamSectionItem> sections = new ArrayList<>();

    private String cutoffMode = "off"; // off | manual | auto
    private String initialMinSample = "30";
    private final Map<String, String> initialManualCutoffStrings = new LinkedHashMap<>();
    private String initialOfficialYear = "";
    private final Map<String, String> initialOfficialCutoffStrings = new LinkedHashMap<>();

    // Collapsible sections
    private boolean expandSections = false;
    private boolean expandSyllabus = false;
    private boolean expandCutoffs = false;
    private boolean expandOfficialCutoffs = false;
    private boolean expandPromptNotes = false;

    private boolean saving = false;
    private boolean destroyed = false;
    private boolean autoFocusTriggered = false;
    private boolean draftPromptChecked = false;
    private boolean suppressDraftSave = false;

    private EveAdminExamEditorFragment(
            int mode,
            @Nullable EveAdminModels.AdminExamItem existing,
            @Nullable EveAdminModels.AdminExamItem parentExam,
            @Nullable Runnable onSaved) {
        this.mode = mode;
        this.existing = existing;
        this.parentExam = parentExam;
        this.onSaved = onSaved;
        initInitialValues();
    }

    private void initInitialValues() {
        cutoffCategories.clear();
        cutoffCategories.addAll(EveAdminExamEditorHelper.STANDARD_CUTOFF_CATEGORIES);

        final EveAdminModels.AdminExamItem seed;
        if ((mode == MODE_EDIT_EXAM || mode == MODE_CLONE_EXAM) && existing != null) {
            seed = existing;
        } else if (mode == MODE_CREATE_SUB_EXAM && parentExam != null) {
            seed = parentExam;
        } else {
            seed = null;
        }

        if (seed != null) {
            if (mode == MODE_EDIT_EXAM) {
                initialName = seed.examName != null ? seed.examName : "";
                initialPublishMode = EveAdminDialogUi.normalizePublishMode(seed.publishMode);
                avatarUrl = seed.avatarUrl != null ? seed.avatarUrl : "";
                initialSyllabusFileName = seed.syllabusFileName != null ? seed.syllabusFileName : "";
            } else if (mode == MODE_CLONE_EXAM) {
                String baseName = seed.examName != null ? seed.examName.trim() : "Exam";
                initialName = baseName.isEmpty() ? "Exam (Copy)" : (baseName + " (Copy)");
                String normMode = EveAdminDialogUi.normalizePublishMode(seed.publishMode);
                initialPublishMode = "archived".equals(normMode) ? "draft" : normMode;
            } else {
                // MODE_CREATE_SUB_EXAM: empty name, full parent defaults inherited and freely editable!
                initialName = "";
                initialPublishMode = "live";
            }

            initialCategory = !TextUtils.isEmpty(seed.category) ? seed.category : "";
            initialMinutes = String.valueOf(seed.timeLimitMinutes > 0 ? seed.timeLimitMinutes : 60);
            initialCount = String.valueOf(seed.questionCount > 0 ? seed.questionCount : 25);
            initialNeg = !TextUtils.isEmpty(seed.negativeMarkingText) ? seed.negativeMarkingText : "0";
            String lang = !TextUtils.isEmpty(seed.aiLanguage)
                    ? seed.aiLanguage.trim().toLowerCase(Locale.US)
                    : "bilingual";
            initialLanguage = (mode == MODE_CLONE_EXAM)
                    ? "bilingual"
                    : (("english".equals(lang) || "hindi".equals(lang) || "bilingual".equals(lang)) ? lang : "bilingual");

            avatarEmoji = seed.avatarEmoji != null ? seed.avatarEmoji : "";
            avatarColor = seed.avatarColor;
            initialSyllabusUrl = seed.officialSyllabusUrl != null ? seed.officialSyllabusUrl : "";
            initialSyllabusOutline = seed.syllabusOutline != null ? seed.syllabusOutline : "";
            targetExamDate = seed.targetExamDate != null ? seed.targetExamDate : "";
            accessRule = !TextUtils.isEmpty(seed.accessRule) ? seed.accessRule : "free";
            initialFreeLimit = seed.freeMockLimit > 0 ? String.valueOf(seed.freeMockLimit) : "2";
            enableFullTests = seed.enableFullTests;
            enableTopicTests = seed.enableTopicTests;
            enablePyqTests = seed.enablePyqTests;
            enableLeaderboard = seed.enableLeaderboard;

            EveAdminModels.MarkingRules mr = seed.markingRules;
            if (mr != null) {
                initialTotalMarks = EveAdminModels.MarkingRules.formatCompactNumber(mr.totalMarks);
                initialNeg = !TextUtils.isEmpty(mr.wrongPenaltyText) ? mr.wrongPenaltyText : initialNeg;
                omrFifthOptionEnabled = mr.omrFifthOptionEnabled;
                initialBlank = !TextUtils.isEmpty(mr.blankPenaltyText) ? mr.blankPenaltyText : "0";
                initialDisqualifyPct = EveAdminModels.MarkingRules.formatCompactNumber(mr.disqualifyBlankPct);
                initialExtraMinE = String.valueOf(Math.max(0, mr.extraMinutesForE));
            } else {
                initialTotalMarks = initialCount;
            }

            if (seed.sections != null && !seed.sections.isEmpty()) {
                sections.addAll(seed.sections);
                expandSections = true;
            }

            String cMode = !TextUtils.isEmpty(seed.cutoffMode) ? seed.cutoffMode.trim().toLowerCase(Locale.US) : "";
            if ("manual".equals(cMode) || "auto".equals(cMode) || "off".equals(cMode)) {
                cutoffMode = cMode;
            } else {
                cutoffMode = !seed.cutoffs.isEmpty() ? "manual" : "off";
            }
            initialMinSample = String.valueOf(seed.autoCutoffMinSample >= 5 ? seed.autoCutoffMinSample : 30);

            if (seed.cutoffs != null && !seed.cutoffs.isEmpty()) {
                populateCutoffStrings(seed.cutoffs, initialManualCutoffStrings);
                if ("manual".equals(cutoffMode)) {
                    expandCutoffs = true;
                }
            }
            if (seed.officialCutoffYear > 0) {
                initialOfficialYear = String.valueOf(seed.officialCutoffYear);
                expandOfficialCutoffs = true;
            }
            if (seed.officialCutoffs != null && !seed.officialCutoffs.isEmpty()) {
                populateCutoffStrings(seed.officialCutoffs, initialOfficialCutoffStrings);
                expandOfficialCutoffs = true;
            }
            if (!initialSyllabusUrl.isEmpty() || !initialSyllabusFileName.isEmpty()
                    || !initialSyllabusOutline.isEmpty() || !targetExamDate.isEmpty()) {
                expandSyllabus = true;
            }
        } else {
            initialName = "";
            initialCategory = "";
            initialMinutes = "";
            initialCount = "";
            initialTotalMarks = "";
            initialNeg = "";
            initialPublishMode = "live";
            initialLanguage = "bilingual";
            omrFifthOptionEnabled = false;
            initialBlank = "0";
            initialDisqualifyPct = "10";
            initialExtraMinE = "0";
            cutoffMode = "off";
            initialMinSample = "30";
        }

        selectedNeg = initialNeg;
        customNegVisible = !initialNeg.isEmpty() && !isPresetValue(NEG_PRESETS, initialNeg);
        selectedBlank = initialBlank;
        customBlankVisible = !initialBlank.isEmpty() && !isPresetValue(BLANK_PRESETS, initialBlank);
        selectedPublishMode = initialPublishMode;
        selectedLanguage = initialLanguage;
    }

    private void populateCutoffStrings(
            @NonNull Map<String, Double> source,
            @NonNull Map<String, String> dest) {
        for (Map.Entry<String, Double> entry : source.entrySet()) {
            String key = entry.getKey() != null ? entry.getKey().trim() : "";
            if (key.isEmpty() || entry.getValue() == null) continue;
            if ("OBC".equalsIgnoreCase(key) && source.containsKey("OBC (NCL)")) {
                continue;
            }
            String canonical = "OBC".equalsIgnoreCase(key) ? "OBC (NCL)" : key;
            if (!containsCategoryIgnoreCase(cutoffCategories, canonical)) {
                cutoffCategories.add(canonical);
            }
            dest.put(canonical, EveAdminModels.MarkingRules.formatCompactNumber(entry.getValue()));
        }
    }

    private static boolean containsCategoryIgnoreCase(@NonNull List<String> list, @NonNull String target) {
        for (String item : list) {
            if (item.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private static boolean isPresetValue(String[] presets, @Nullable String val) {
        if (val == null) return true;
        String clean = val.trim();
        for (String p : presets) {
            if (!"Custom".equals(p) && p.equals(clean)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        if ((mode == MODE_EDIT_EXAM || mode == MODE_CLONE_EXAM) && existing == null) {
            return false;
        }
        if (mode == MODE_CREATE_SUB_EXAM && parentExam == null) {
            return false;
        }
        return super.onFragmentCreate();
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
        if (saving) {
            return false;
        }
        if (fragmentView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout emojiHost =
                    (EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) fragmentView;
            if (emojiHost.isAnyPopupShowing()) {
                if (invoked) {
                    emojiHost.hideAllPopups(true);
                }
                return false;
            }
        } else if (nameInput != null && nameInput.isPopupShowing()) {
            if (invoked) {
                nameInput.hidePopup(true);
            }
            return false;
        }
        if (hasUnsavedChanges()) {
            if (invoked) {
                EveAdminUiChrome.showDiscardChangesDialog(this, () -> {
                    clearSavedDraftSafely();
                    finishFragment();
                });
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        autoFocusTriggered = false;
        setHasOwnBackground(true);
        Theme.ResourcesProvider rp = getResourceProvider();

        String title;
        String subtitle;
        if (mode == MODE_EDIT_EXAM && existing != null) {
            title = "Edit Exam";
            subtitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(existing.examName);
        } else if (mode == MODE_CLONE_EXAM && existing != null) {
            title = "Clone Exam";
            subtitle = "From " + EveAnimatedEmojiHelper.stripMarkupToPlainText(existing.examName);
        } else if (mode == MODE_CREATE_SUB_EXAM && parentExam != null) {
            title = "New Sub-Exam";
            subtitle = "Under " + EveAnimatedEmojiHelper.stripMarkupToPlainText(parentExam.examName);
        } else {
            title = "New Exam";
            subtitle = "Search online or enter exam details";
        }

        avatarPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
            @Override
            public void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap) {
                handlePickedAvatar(imageBytes, mimeType, "", previewBitmap);
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                handlePickedAvatar(fallbackPngBytes, mimeType, descriptor, previewBitmap);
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
                handlePickedAvatar(fallbackPngBytes, mimeType, descriptor, previewBitmap);
            }

            @Override
            public void onAvatarRemoved() {
                avatarDecodeSeq++;
                pendingAvatarBytes = null;
                cachedAvatarPreviewBitmap = null;
                pendingAvatarEmojiDescriptor = "";
                pendingAvatarRemoved = true;
                avatarUrl = "";
                avatarEmoji = "";
                refreshAvatarPreview();
                updateList();
                persistDraftSafely();
            }
        });

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                title,
                subtitle,
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (saving) return;
                            if (fragmentView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
                                EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout emojiHost =
                                        (EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) fragmentView;
                                if (emojiHost.isAnyPopupShowing()) {
                                    emojiHost.hideAllPopups(true);
                                    return;
                                }
                            }
                            if (hasUnsavedChanges()) {
                                EveAdminUiChrome.showDiscardChangesDialog(
                                        EveAdminExamEditorFragment.this,
                                        () -> {
                                            clearSavedDraftSafely();
                                            finishFragment();
                                        });
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_SAVE) {
                            saveExam();
                        } else if (id == MENU_EXTRACT_URL) {
                            openExtractFromUrlDialog();
                        } else if (id == MENU_EXTRACT_PDF) {
                            launchAiPdfPicker();
                        } else if (id == MENU_RECHECK_SYLLABUS) {
                            runSyllabusRecheck();
                        }
                    }
                },
                this::updateEditorColors
        );
        listView = chrome.listView;

        buildIdentityCard(context, chrome.rootView, rp);
        buildRulesCard(context, rp);
        buildLiveSummaryCard(context, rp);
        buildSyllabusCard(context, rp);
        buildFreeLimitCard(context, rp);
        buildCutoffsCard(context, rp);
        buildOfficialCutoffsCard(context, rp);
        buildPromptCard(context, rp);

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            if (mode == MODE_CREATE_EXAM) {
                SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, rp);
                moreItem.setContentDescription("More import options");
                moreItem.addSubItem(MENU_EXTRACT_URL, R.drawable.msg_link, "Extract from Official URL");
                moreItem.addSubItem(MENU_EXTRACT_PDF, R.drawable.msg_view_file, "Extract from Notification PDF");
            } else if (mode == MODE_EDIT_EXAM && existing != null) {
                SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, rp);
                moreItem.setContentDescription("More syllabus options");
                moreItem.addSubItem(MENU_RECHECK_SYLLABUS, R.drawable.msg_retry, "Re-check syllabus");
            }
            doneButton = EveAdminUiChrome.attachDoneButton(
                    menu, MENU_SAVE, context, rp, mode == MODE_EDIT_EXAM ? "Save" : (mode == MODE_CLONE_EXAM ? "Clone" : "Create"));
            syncDoneButtonState();
        }
        refreshAvatarPreview();
        refreshLiveSummary();
        refreshCutoffSanityHint();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(false);
        }

        maybeOfferDraftRestore();
        if (mode == MODE_EDIT_EXAM && existing != null && !existing.id.trim().isEmpty()) {
            loadReopenedSyllabusMeta(existing.id);
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    private void handlePickedAvatar(
            @NonNull byte[] imageBytes,
            @NonNull String mimeType,
            @NonNull String descriptor,
            @Nullable Bitmap previewBitmap) {
        final int decodeSeq = ++avatarDecodeSeq;
        pendingAvatarBytes = imageBytes;
        pendingAvatarMime = mimeType;
        pendingAvatarEmojiDescriptor = descriptor;
        pendingAvatarRemoved = false;
        if (!descriptor.isEmpty()) {
            avatarEmoji = descriptor;
        }
        if (previewBitmap != null && !previewBitmap.isRecycled()) {
            cachedAvatarPreviewBitmap = previewBitmap;
            if (avatarPreviewView != null) {
                EveAdminAvatarChrome.enforceCircularOutline(avatarPreviewView, 52);
                avatarPreviewView.setImageBitmap(previewBitmap);
            }
        } else if (imageBytes.length > 0) {
            cachedAvatarPreviewBitmap = null;
            final byte[] bytesCopy = imageBytes;
            // R18: Move avatar bitmap decoding off Telegram's shared Utilities.globalQueue onto bounded PDF/media IO executor.
            EvePdfHelper.runOnPdfIoExecutor(() -> {
                Bitmap decoded = decodeDownsampledBitmap(bytesCopy, dp(128));
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || decodeSeq != avatarDecodeSeq || decoded == null || decoded.isRecycled()) {
                        if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                        return;
                    }
                    cachedAvatarPreviewBitmap = decoded;
                    if (avatarPreviewView != null) {
                        EveAdminAvatarChrome.enforceCircularOutline(avatarPreviewView, 52);
                        avatarPreviewView.setImageBitmap(decoded);
                    }
                });
            });
        }
        if (avatarHintView != null) {
            avatarHintView.setText(mode == MODE_EDIT_EXAM ? "Tap to change DP / Emoji (will save on update)" : "Avatar queued (uploads right on Create)");
        }
        persistDraftSafely();
        updateList();
    }

    @Nullable
    private static Bitmap decodeDownsampledBitmap(@NonNull byte[] bytes, int maxDimPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            int sample = 1;
            int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxDimPx > 0 && maxSide / sample > maxDimPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @NonNull
    private static byte[] compressAvatarBytesIfNeeded(@NonNull byte[] source, @NonNull String mimeType) {
        // Leave small payloads and GIF/WebP animations untouched; downsample oversized raster images off-thread.
        String lowerMime = mimeType.toLowerCase(Locale.US);
        if (source.length <= 512 * 1024 || lowerMime.contains("gif") || lowerMime.contains("webp")) {
            return source;
        }
        Bitmap bmp = null;
        Bitmap scaled = null;
        try {
            bmp = decodeDownsampledBitmap(source, 512);
            if (bmp == null) {
                return source;
            }
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int maxSide = Math.max(w, h);
            Bitmap target = bmp;
            if (maxSide > 512) {
                float scale = 512f / (float) maxSide;
                scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
                target = scaled;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Bitmap.CompressFormat fmt = lowerMime.contains("png") ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            int quality = fmt == Bitmap.CompressFormat.PNG ? 100 : 88;
            if (target.compress(fmt, quality, bos)) {
                byte[] out = bos.toByteArray();
                if (out.length > 0 && out.length < source.length) {
                    return out;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (scaled != null && scaled != bmp && !scaled.isRecycled()) {
                scaled.recycle();
            }
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
        return source;
    }

    private void openAvatarPicker() {
        if (avatarPicker == null || saving) return;
        boolean hasExisting = pendingAvatarBytes != null
                || (!avatarUrl.trim().isEmpty() && !pendingAvatarRemoved)
                || !avatarEmoji.trim().isEmpty();
        avatarPicker.open(hasExisting);
    }

    private void refreshAvatarPreview() {
        if (avatarPreviewView == null || avatarDrawable == null) return;
        if (cachedAvatarPreviewBitmap != null && !cachedAvatarPreviewBitmap.isRecycled()) {
            EveAdminAvatarChrome.enforceCircularOutline(avatarPreviewView, 52);
            avatarPreviewView.setImageBitmap(cachedAvatarPreviewBitmap);
            return;
        }
        if (pendingAvatarBytes != null && pendingAvatarBytes.length > 0) {
            final int decodeSeq = ++avatarDecodeSeq;
            final byte[] bytesCopy = pendingAvatarBytes;
            // R18: Move avatar bitmap decoding off Telegram's shared Utilities.globalQueue onto bounded PDF/media IO executor.
            EvePdfHelper.runOnPdfIoExecutor(() -> {
                Bitmap bmp = decodeDownsampledBitmap(bytesCopy, dp(128));
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || decodeSeq != avatarDecodeSeq || bmp == null || bmp.isRecycled()) {
                        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                        return;
                    }
                    cachedAvatarPreviewBitmap = bmp;
                    if (avatarPreviewView != null) {
                        EveAdminAvatarChrome.enforceCircularOutline(avatarPreviewView, 52);
                        avatarPreviewView.setImageBitmap(bmp);
                    }
                });
            });
            return;
        }
        String previewName = nameInput != null ? EveAnimatedEmojiHelper.stripMarkupToPlainText(
                EveAnimatedEmojiHelper.encode(nameInput.getText())) : initialName;
        if (previewName.trim().isEmpty()) {
            previewName = !initialCategory.isEmpty() ? initialCategory : "Exam";
        }
        EveAdminAvatarChrome.bindExamAvatar(
                avatarPreviewView,
                avatarDrawable,
                existing != null ? existing.id : "new-exam",
                previewName,
                pendingAvatarRemoved ? "" : avatarUrl,
                pendingAvatarRemoved ? "" : avatarEmoji,
                avatarColor,
                52,
                getResourceProvider());
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK_SYLLABUS_PDF && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            handlePickedSyllabusUri(data.getData());
            return;
        }
        if (requestCode == REQ_PICK_AI_PDF && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            handlePickedAiPdfUri(data.getData());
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

    private void launchSyllabusPdfPicker() {
        Activity act = getParentActivity();
        if (act == null || saving) return;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        startActivityForResult(Intent.createChooser(intent, "Select Syllabus PDF"), REQ_PICK_SYLLABUS_PDF);
    }

    private void handlePickedSyllabusUri(@NonNull Uri uri) {
        Activity act = getParentActivity();
        if (act == null) return;
        // R18/R19: Avoid Activity retention, isolate heavy 15 MB PDF read off Utilities.globalQueue,
        // and verify full owner/account/generation snapshot before opening sheet.
        final Context appCtx = act.getApplicationContext();
        final EveAdminExamEditorHelper.CallbackSnapshot pickSnap = captureCallbackSnapshot(stagedPdfSeq);
        repo.runDownloadTask(() -> {
            try {
                byte[] bytes = EveAdminExamPromptFragment.readUriBytes(appCtx, uri, MAX_SYLLABUS_PDF_BYTES);
                String name = EveAdminExamPromptFragment.resolveFileName(appCtx, uri);
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCallbackSnapshotStale(pickSnap, stagedPdfSeq)) return;
                    if (bytes == null || bytes.length == 0) {
                        if (BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin(
                                    EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("too_large")).show();
                        }
                        return;
                    }
                    String validationCode = EvePdfHelper.validateOfficialPdfBytes(bytes);
                    if (!validationCode.isEmpty()) {
                        if (BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin(
                                    EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(validationCode)).show();
                        }
                        return;
                    }
                    String safeName = TextUtils.isEmpty(name) ? "syllabus.pdf" : name;
                    String initialUrl = !TextUtils.isEmpty(textOr(syllabusUrlInput, ""))
                            ? textOr(syllabusUrlInput, "")
                            : stagedOfficialSyllabusUrl;
                    openConfirmOfficialPdfSheet(bytes, safeName, initialUrl, "admin_upload");
                });
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && BulletinFactory.canShowBulletin(this)) {
                        BulletinFactory.of(this).createErrorBulletin("Could not read PDF file.").show();
                    }
                });
            }
        });
    }

    private String resolveInAppPortal(String examName) {
        String typed = textOr(syllabusUrlInput, "");
        if (EvePdfHelper.isAllowlistedOfficialUrl(stagedRecommendedPortalUrl) && stagedSyllabusUrl.isEmpty()) {
            return stagedRecommendedPortalUrl;
        }
        if (EvePdfHelper.isAllowlistedOfficialUrl(typed)) return typed;
        String url = EveOfficialBoardRegistry.resolveUrlOrFallback(
                EvePdfHelper.isAllowlistedOfficialUrl(stagedOfficialSyllabusUrl) ? stagedOfficialSyllabusUrl : "",
                examName, linkedConductingBoard);
        return EvePdfHelper.isAllowlistedOfficialUrl(url) ? url : "";
    }

    private void launchOfficialPortalWebView() {
        if (destroyed || saving) return;
        String currentExamName = nameInput != null && nameInput.getText() != null
                ? EveAnimatedEmojiHelper.encode(nameInput.getText()).trim()
                : "";
        if (currentExamName.isEmpty()) {
            currentExamName = linkedOfficialName;
        }
        String portalUrl = resolveInAppPortal(currentExamName);
        final EveAdminExamEditorHelper.CallbackSnapshot portalSnap = captureCallbackSnapshot(stagedPdfSeq);
        if (portalUrl.isEmpty()) {
            expandSyllabus = true;
            updateList();
            if (BulletinFactory.canShowBulletin(this)) {
                BulletinFactory.of(this).createErrorBulletin(
                        "No official portal URL found — paste an https:// URL in Syllabus URL or pick PDF manually.").show();
            }
            return;
        }
        String titleHint = !currentExamName.isEmpty() ? currentExamName : linkedConductingBoard;
        EveOfficialPortalWebViewSheet sheet = new EveOfficialPortalWebViewSheet(
                this,
                portalUrl,
                titleHint,
                new EveOfficialPortalWebViewSheet.PdfCaptureListener() {
                    @Override
                    public void onPdfCaptured(
                            @NonNull byte[] pdfBytes,
                            @NonNull String fileName,
                            @NonNull String sourceUrl,
                            @NonNull String captureMethod) {
                        if (destroyed || saving || isCallbackSnapshotStale(portalSnap, stagedPdfSeq)) return;
                        openConfirmOfficialPdfSheet(pdfBytes, fileName, sourceUrl, captureMethod);
                    }

                    @Override
                    public void onCaptureError(@NonNull String failureReason, @NonNull String message) {
                        if (destroyed || saving || isCallbackSnapshotStale(portalSnap, stagedPdfSeq)) return;
                        stagedFailureReason = failureReason;
                        stagedSyllabusStatusNote = message;
                        expandSyllabus = true;
                        updateStagedPdfBarUi();
                        updateList();
                    }
                });
        sheet.show();
    }

    private void openConfirmOfficialPdfSheet(
            @NonNull byte[] pdfBytes,
            @NonNull String fileName,
            @Nullable String sourceUrl,
            @NonNull String captureMethod) {
        if (destroyed) return;
        String currentExamName = !linkedOfficialName.isEmpty()
                ? linkedOfficialName
                : (nameInput != null && nameInput.getText() != null
                        ? EveAnimatedEmojiHelper.encode(nameInput.getText()).trim()
                        : "");
        int parsedYear = parseBoundedPositive(textOr(officialYearInput, ""), 0);
        String editExamId = mode == MODE_EDIT_EXAM && existing != null ? existing.id : "";
        final EveAdminExamEditorHelper.CallbackSnapshot confirmSnap = captureCallbackSnapshot(stagedPdfSeq);
        EveConfirmOfficialPdfSheet sheet = new EveConfirmOfficialPdfSheet(
                this,
                repo,
                pdfBytes,
                fileName,
                sourceUrl,
                captureMethod,
                linkedConductingBoard,
                currentExamName,
                parsedYear,
                editExamId,
                new EveConfirmOfficialPdfSheet.ConfirmListener() {
                    @Override
                    public void onConfirmed(
                            @NonNull EveAdminModels.StagedSyllabusResult staged,
                            @NonNull byte[] confirmedBytes,
                            @NonNull String confirmedFileName,
                            @NonNull String confirmedSourceUrl,
                            @NonNull String confirmedCaptureMethod,
                            @NonNull String boardName,
                            @NonNull String examName,
                            int officialYear,
                            @NonNull String syllabusPageRange,
                            @NonNull String extractedOutline) {
                        if (isCallbackSnapshotStale(confirmSnap, stagedPdfSeq)) return;
                        stagedPdfSeq++;
                        stagedInFlightKey = "";
                        if (!syllabusPageRange.isEmpty() && stagedSyllabusPageRange.isEmpty()) {
                            stagedSyllabusPageRange = syllabusPageRange;
                        }
                        if (officialYear >= 1990 && officialYear <= 2100 && selectedOfficialYear <= 0) {
                            selectedOfficialYear = officialYear;
                        }
                        if (!extractedOutline.isEmpty() && syllabusOutlineInput != null) {
                            syllabusOutlineInput.setText(extractedOutline);
                        }
                        if (linkedConductingBoard.isEmpty() && !boardName.isEmpty()) {
                            linkedConductingBoard = boardName;
                        }
                        applyStagedSyllabusSuccess(
                                staged,
                                confirmedFileName,
                                currentTargetExamName(),
                                confirmedSourceUrl,
                                confirmedCaptureMethod);
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            String badge = EveAdminExamEditorHelper.formatVerificationBadgeLabel(
                                    stagedVerificationStatus, stagedCaptureMethod, stagedMirrorSourceUrl);
                            BulletinFactory.of(EveAdminExamEditorFragment.this).createSimpleBulletin(
                                    R.raw.contact_check,
                                    "PDF attached (" + badge + "): " + stagedSyllabusFileName).show();
                        }
                    }
                });
        sheet.setCanonicalIdentity(buildCurrentIdentityRequest());
        sheet.show();
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        if (isOpen && !backward && !autoFocusTriggered && nameInput != null && nameInput.getEditText() != null) {
            autoFocusTriggered = true;
            EditTextBoldCursor et = nameInput.getEditText();
            et.requestFocus();
            et.setSelection(et.length());
            if (getParentActivity() != null) {
                AndroidUtilities.showKeyboard(et);
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (nameInput != null) nameInput.onResume();
        if (avatarPicker != null) avatarPicker.onResume();
        // R8 (EVE-4B Batch 2.0): Preserve review confirmation dialog & token seamlessly after Preview PDF -> Back.
        if (reopenReviewAfterPreview && pendingReviewResult != null && pendingReviewSnap != null && !destroyed) {
            final EveAdminModels.StagedSyllabusResult reviewCopy = pendingReviewResult;
            final EveAdminExamEditorHelper.CallbackSnapshot snapCopy = pendingReviewSnap;
            reopenReviewAfterPreview = false;
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && pendingReviewResult == reviewCopy && !isCallbackSnapshotStale(snapCopy, stagedPdfSeq)) {
                    openPendingOcrReview(snapCopy, reviewCopy);
                }
            });
        }
    }

    @Override
    public void onPause() {
        if (fragmentView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) fragmentView).pauseEmojiFields();
        } else if (nameInput != null) {
            nameInput.onPause();
        }
        if (avatarPicker != null) avatarPicker.onPause();
        if (fragmentView != null) {
            AndroidUtilities.hideKeyboard(fragmentView);
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        avatarDecodeSeq++;
        stagedPdfSeq++;
        cancelAndClearActiveDeviceFallbackHandle();
        cachedStagedPdfFile = null;
        pendingDeviceFallbackOfficialUrl = null;
        pendingDeviceFallbackPdfBytes = null;
        pendingReviewResult = null;
        pendingReviewSnap = null;
        reopenReviewAfterPreview = false;
        stagedExtractedCredentials = null;
        stagedCredentialConflicts.clear();
        cancelSaveTimeout();
        cancelPendingSuggest();
        resetSuggestState();
        dismissAiProgressDialog();
        if (fragmentView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) fragmentView).destroyEmojiFields();
        } else if (nameInput != null) {
            nameInput.onDestroy();
        }
        if (avatarPicker != null) avatarPicker.destroy();
        super.onFragmentDestroy();
    }

    public void applyExamPreset(@NonNull EveAdminModels.ExamPresetItem preset) {
        suppressDraftSave = true;
        suppressSuggestSearch = true;
        suppressTimeSync = true;
        try {
            if (nameInput != null && TextUtils.isEmpty(EveAnimatedEmojiHelper.encode(nameInput.getText()).trim())) {
                nameInput.setText(preset.name);
            }
            if (categoryInput != null) {
                categoryInput.setText(preset.category);
            } else {
                initialCategory = preset.category;
            }
            if (minutesInput != null) {
                minutesInput.setText(String.valueOf(preset.timeLimitMinutes));
            }
            if (countInput != null) {
                countInput.setText(String.valueOf(preset.questionCount));
            }
            EveAdminModels.MarkingRules mr = preset.markingRules;
            if (totalMarksInput != null) {
                totalMarksInput.setText(EveAdminModels.MarkingRules.formatCompactNumber(mr.totalMarks));
            }
            String negTxt = !TextUtils.isEmpty(mr.wrongPenaltyText) ? mr.wrongPenaltyText : preset.negativeMarkingText;
            if (EveAdminExamEditorHelper.isUnresolvedPenalty(negTxt)) {
                negativeMarkUnresolved = true;
                customNegVisible = false;
                selectedNeg = "";
                if (customNegInput != null) customNegInput.setText("");
                if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
            } else if (isPresetValue(NEG_PRESETS, negTxt)) {
                negativeMarkUnresolved = false;
                customNegVisible = false;
                selectedNeg = negTxt;
                if (customNegInput != null) customNegInput.setText("");
                if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
            } else {
                negativeMarkUnresolved = false;
                customNegVisible = true;
                if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
                if (customNegInput != null) customNegInput.setText(negTxt);
            }
            markFieldOwner("neg", "auto");

            omrFifthOptionEnabled = mr.omrFifthOptionEnabled;
            omrExtraMinutesValue = Math.max(0, Math.min(60, mr.extraMinutesForE));
            baseTimeLimitMinutes = EveAdminExamEditorHelper.computeBaseTimeLimit(
                    preset.timeLimitMinutes, omrExtraMinutesValue, omrFifthOptionEnabled);
            if (omrToggleCell != null) omrToggleCell.setChecked(omrFifthOptionEnabled);
            if (omrContainer != null) omrContainer.setVisibility(omrFifthOptionEnabled ? View.VISIBLE : View.GONE);
            if (isPresetValue(BLANK_PRESETS, mr.blankPenaltyText)) {
                customBlankVisible = false;
                selectedBlank = mr.blankPenaltyText;
                if (customBlankOutline != null) customBlankOutline.setVisibility(View.GONE);
            } else {
                customBlankVisible = true;
                if (customBlankOutline != null) customBlankOutline.setVisibility(View.VISIBLE);
                if (customBlankInput != null) customBlankInput.setText(mr.blankPenaltyText);
            }
            if (disqualifyPctInput != null) {
                disqualifyPctInput.setText(EveAdminModels.MarkingRules.formatCompactNumber(mr.disqualifyBlankPct));
            }
            if (extraMinutesInput != null) {
                extraMinutesInput.setText(String.valueOf(omrExtraMinutesValue));
            }

            selectedLanguage = preset.aiLanguage;
            if (promptInput != null) {
                promptInput.setText("");
            }

            if (!preset.avatarEmoji.isEmpty() && pendingAvatarBytes == null && !pendingAvatarRemoved) {
                avatarEmoji = preset.avatarEmoji;
                if (preset.avatarColor >= 0) avatarColor = preset.avatarColor;
            }
            if (!preset.officialSourceUrl.isEmpty() && syllabusUrlInput != null
                    && TextUtils.isEmpty(textOr(syllabusUrlInput, ""))) {
                syllabusUrlInput.setText(preset.officialSourceUrl);
            }

            sections.clear();
            if (preset.sections != null && !preset.sections.isEmpty()) {
                sections.addAll(preset.sections);
                expandSections = true;
            }

            activeBundleSubExams.clear();
            if (mode == MODE_CREATE_EXAM && preset.isBundle && preset.bundleSubExams != null && !preset.bundleSubExams.isEmpty()) {
                int cap = Math.min(EveAdminExamEditorHelper.MAX_BUNDLE_SUB_EXAMS, preset.bundleSubExams.size());
                for (int i = 0; i < cap; i++) {
                    activeBundleSubExams.add(preset.bundleSubExams.get(i));
                }
            }

            if (preset.cutoffs != null && !preset.cutoffs.isEmpty()) {
                cutoffMode = "manual";
                expandCutoffs = true;
                applyCutoffsToInputs(preset.cutoffs, manualCutoffInputs, true);
            } else {
                cutoffMode = "off";
            }

            if (preset.officialCutoffYear > 0 && officialYearInput != null) {
                officialYearInput.setText(String.valueOf(preset.officialCutoffYear));
                expandOfficialCutoffs = true;
            }
            if (preset.officialCutoffs != null && !preset.officialCutoffs.isEmpty()) {
                expandOfficialCutoffs = true;
                applyCutoffsToInputs(preset.officialCutoffs, officialCutoffInputs, false);
            }
        } finally {
            suppressTimeSync = false;
            suppressDraftSave = false;
            suppressSuggestSearch = false;
        }
        updateOmrTimeBreakdownUi();

        Theme.ResourcesProvider rp = getResourceProvider();
        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
        clearCutoffErrors();
        refreshAvatarPreview();
        refreshCutoffSanityHint();
        refreshLiveSummary();
        updateList();
        persistDraftSafely();

        if (BulletinFactory.canShowBulletin(this)) {
            String msg = "Applied " + preset.name + (activeBundleSubExams.isEmpty() ? "" : " (" + activeBundleSubExams.size() + " bundle sub-exams)");
            if (preset.isStale) {
                msg += " — Note: Preset verified " + preset.verifiedOn + " (>12m stale)";
            }
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, msg).show();
        }
    }

    private void launchAiPdfPicker() {
        Activity act = getParentActivity();
        if (act == null || saving || aiLookupInFlight) return;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        startActivityForResult(Intent.createChooser(intent, "Select Notification PDF (max 15 MB)"), REQ_PICK_AI_PDF);
    }

    private void handlePickedAiPdfUri(@NonNull Uri uri) {
        Activity act = getParentActivity();
        if (act == null) return;
        // R13/R19: Support up to 15 MB binary multipart PDF metadata inspection (zero Base64 bloat for large PDFs)
        // and verify full owner/account/generation snapshot + pick ordering before updating editor state.
        final Context appCtx = act.getApplicationContext();
        final int pickSeq = ++aiPdfPickSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot pickSnap = captureCallbackSnapshot(lookupSeq);
        repo.runDownloadTask(() -> {
            try {
                byte[] bytes = EveAdminExamPromptFragment.readUriBytes(appCtx, uri, EvePdfHelper.OFFICIAL_MAX_PDF_BYTES);
                String name = EveAdminExamPromptFragment.resolveFileName(appCtx, uri);
                if (bytes == null || bytes.length == 0) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (pickSeq == aiPdfPickSeq && !isCallbackSnapshotStale(pickSnap, lookupSeq) && BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin("PDF could not be read or exceeds 15 MB.").show();
                        }
                    });
                    return;
                }
                if (!EvePdfHelper.hasPdfMagicBytes(bytes)) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (pickSeq == aiPdfPickSeq && !isCallbackSnapshotStale(pickSnap, lookupSeq) && BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin("Selected file is not a valid PDF (%PDF- header missing).").show();
                        }
                    });
                    return;
                }
                final String safeName = TextUtils.isEmpty(name) ? "notification.pdf" : name;
                if (bytes.length > MAX_AI_PDF_BYTES) {
                    // R0b: Hash up to 15 MB OFF the UI thread so the main thread never stalls and
                    // distinct equal-size files never collide on requestKey.
                    final byte[] rawPdf = bytes;
                    final String precomputedSha = EvePdfHelper.sha256Hex(rawPdf);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (pickSeq != aiPdfPickSeq || isCallbackSnapshotStale(pickSnap, lookupSeq)) return;
                        String nameText = (nameInput != null && nameInput.getText() != null)
                                ? nameInput.getText().toString().trim()
                                : "";
                        String targetName = !linkedOfficialName.isEmpty()
                                ? linkedOfficialName
                                : (!nameText.isEmpty() ? nameText : safeName);
                        // R5/R0b: Manual picked PDFs MUST carry captureMethod="admin_upload" (never "webview_capture"),
                        // and show the staging bulletin ONLY after staging actually starts.
                        boolean started = startStageOfficialSyllabusPdf(
                                "", "", safeName, Collections.emptyList(), targetName, rawPdf, "admin_upload", precomputedSha);
                        if (started && BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createSimpleBulletin(
                                    R.raw.info,
                                    "Staging " + safeName + " (up to 15 MB) for deterministic PDF verification & credential extraction...").show();
                        }
                    });
                    return;
                }
                String base64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                JSONObject payload = new JSONObject();
                payload.put("mode", "pdf");
                payload.put("pdfBase64", base64);
                payload.put("fileName", safeName);
                AndroidUtilities.runOnUIThread(() -> {
                    if (pickSeq == aiPdfPickSeq && !isCallbackSnapshotStale(pickSnap, lookupSeq)) {
                        runAiExamLookup(payload, "Extracting exam pattern from " + safeName + "...");
                    }
                });
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (pickSeq == aiPdfPickSeq && !isCallbackSnapshotStale(pickSnap, lookupSeq) && BulletinFactory.canShowBulletin(this)) {
                        BulletinFactory.of(this).createErrorBulletin("Failed to read PDF: " + t.getMessage()).show();
                    }
                });
            }
        });
    }

    private void dismissAiProgressDialog() {
        if (aiProgressDialog != null) {
            try {
                aiProgressDialog.dismiss();
            } catch (Throwable ignored) {
                FileLog.e("EveAdminExamEditor: failed to dismiss AI progress dialog", ignored);
            }
            aiProgressDialog = null;
        }
    }

    private void runAiExamLookup(@NonNull JSONObject payload, @NonNull String statusText) {
        runAiExamLookup(payload, statusText, true);
    }

    private void runAiExamLookup(@NonNull JSONObject payload, @NonNull String statusText, boolean allowDeviceFallback) {
        if (aiLookupInFlight) return;
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        aiLookupInFlight = true;
        dismissAiProgressDialog();
        aiProgressDialog = new AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER);
        aiProgressDialog.setMessage(statusText);
        aiProgressDialog.setCanCancel(true);
        final int opSeq = ++lookupSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot lookupSnap = captureCallbackSnapshot(opSeq);
        aiProgressDialog.setOnCancelListener(d -> {
            if (!isCallbackSnapshotStale(lookupSnap, lookupSeq)) {
                lookupSeq++;
                aiLookupInFlight = false;
                cancelAndClearActiveDeviceFallbackHandle();
            }
        });
        aiProgressDialog.show();

        final String reqMode = payload.optString("mode", "");
        final String reqOfficialUrl = payload.optString("officialUrl", "").trim();

        EveAdminRepository.ResultCallback<EveAdminModels.AiExamLookupResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiExamLookupResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiExamLookupResult result) {
                        if (isCallbackSnapshotStale(lookupSnap, lookupSeq)) return;
                        aiLookupInFlight = false;
                        dismissAiProgressDialog();
                        if (result == null) return;
                        showAiReviewDialog(result);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (isCallbackSnapshotStale(lookupSnap, lookupSeq)) return;
                        String lookupTransportReason = httpStatus == 504 ? "timeout"
                                : (httpStatus == 502 ? "http_5xx" : "");
                        if (allowDeviceFallback
                                && "url".equals(reqMode)
                                && EvePdfHelper.isAllowlistedOfficialUrl(reqOfficialUrl)
                                && EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(lookupTransportReason, httpStatus)) {
                            final List<String> eligibleUrls = filterAllowlistedEligibleFallbackUrls(
                                    Collections.singletonList(reqOfficialUrl));
                            if (eligibleUrls.isEmpty()) {
                                aiLookupInFlight = false;
                                dismissAiProgressDialog();
                                if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                    BulletinFactory.of(EveAdminExamEditorFragment.this)
                                            .createErrorBulletin("No eligible official syllabus URL available for device fetch. Pick the PDF manually.")
                                            .show();
                                }
                                return;
                            }
                            if (aiProgressDialog != null) {
                                aiProgressDialog.setMessage("Server timed out — fetching official PDF from device...");
                            }
                            // R16/R18/EVE-P3-4A R4: Atomic StreamReadHandle lifecycle on lookup device fetch path
                            // so user cancel, replace, discard, account-change, and destroy cancel blocked reads promptly.
                            final EvePdfHelper.StreamReadHandle lookupFallbackHandle = new EvePdfHelper.StreamReadHandle();
                            replaceActiveDeviceFallbackHandle(lookupFallbackHandle);
                            EvePdfHelper.runOnPdfIoExecutor(() -> {
                                EvePdfHelper.ClientFetchedPdf fetched = EvePdfHelper.fetchDirectOfficialPdfFromDevice(
                                        eligibleUrls, EvePdfHelper.DEVICE_FETCH_TOTAL_BUDGET_MS, lookupFallbackHandle);
                                clearActiveDeviceFallbackHandleIfMatches(lookupFallbackHandle);
                                if (lookupFallbackHandle.isCancelled()) {
                                    AndroidUtilities.runOnUIThread(() -> {
                                        if (!isCallbackSnapshotStale(lookupSnap, lookupSeq)) {
                                            aiLookupInFlight = false;
                                            dismissAiProgressDialog();
                                        }
                                    });
                                    return;
                                }
                                JSONObject encodedPayload = null;
                                boolean needsMultipartStageOnly = false;
                                if (fetched != null && EvePdfHelper.hasPdfMagicBytes(fetched.bytes)) {
                                    if (fetched.bytes.length <= MAX_AI_PDF_BYTES) {
                                        try {
                                            JSONObject pdfPayload = new JSONObject();
                                            pdfPayload.put("mode", "pdf");
                                            pdfPayload.put("pdfBase64", Base64.encodeToString(fetched.bytes, Base64.NO_WRAP));
                                            pdfPayload.put("fileName", EvePdfHelper.buildReadableExamSyllabusFileName("official"));
                                            encodedPayload = pdfPayload;
                                        } catch (Exception ignored) {
                                            encodedPayload = null;
                                        }
                                    } else if (fetched.bytes.length <= EvePdfHelper.OFFICIAL_MAX_PDF_BYTES) {
                                        needsMultipartStageOnly = true;
                                    }
                                }
                                final JSONObject readyPayload = encodedPayload;
                                final boolean stageOnlyViaMultipart = needsMultipartStageOnly;
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (isCallbackSnapshotStale(lookupSnap, lookupSeq)) return;
                                    aiLookupInFlight = false;
                                    dismissAiProgressDialog();
                                    if (readyPayload != null && fetched != null) {
                                        pendingDeviceFallbackOfficialUrl = fetched.finalUrl;
                                        pendingDeviceFallbackPdfBytes = fetched.bytes;
                                        runAiExamLookup(readyPayload, "Extracting exam pattern from device-fetched PDF...", false);
                                        return;
                                    }
                                    if (stageOnlyViaMultipart && fetched != null) {
                                        final byte[] devicePdf = fetched.bytes;
                                        final String deviceFinalUrl = fetched.finalUrl;
                                        pendingDeviceFallbackOfficialUrl = null;
                                        pendingDeviceFallbackPdfBytes = null;
                                        String nameText = (nameInput != null && nameInput.getText() != null)
                                                ? nameInput.getText().toString().trim()
                                                : "";
                                        String safeTarget = !TextUtils.isEmpty(linkedOfficialName)
                                                ? linkedOfficialName
                                                : (!nameText.isEmpty() ? nameText : "official");
                                        startStageOfficialSyllabusPdf(
                                                deviceFinalUrl,
                                                "",
                                                safeTarget,
                                                Collections.singletonList(deviceFinalUrl),
                                                safeTarget,
                                                devicePdf,
                                                "admin_upload");
                                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                            BulletinFactory.of(EveAdminExamEditorFragment.this)
                                                    .createSimpleBulletin(
                                                            R.raw.info,
                                                            "Official PDF exceeds 5 MB inline JSON limit — staging via binary upload (up to 15 MB)...")
                                                    .show();
                                        }
                                        return;
                                    }
                                    pendingDeviceFallbackOfficialUrl = null;
                                    pendingDeviceFallbackPdfBytes = null;
                                    String safeMsg = "Official portal timed out on both server and device. Please download & pick the PDF manually.";
                                    if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                        BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(safeMsg).show();
                                    }
                                });
                            }, () -> {
                                clearActiveDeviceFallbackHandleIfMatches(lookupFallbackHandle);
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (isCallbackSnapshotStale(lookupSnap, lookupSeq)) return;
                                    aiLookupInFlight = false;
                                    dismissAiProgressDialog();
                                    if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                        BulletinFactory.of(EveAdminExamEditorFragment.this)
                                                .createErrorBulletin("PDF download queue is busy — please retry.")
                                                .show();
                                    }
                                });
                            });
                            return;
                        }
                        aiLookupInFlight = false;
                        dismissAiProgressDialog();
                        String safeMsg = !TextUtils.isEmpty(message) ? message : "AI lookup failed. Please retry.";
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(safeMsg).show();
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiExamLookupResult res = repo.exams.lookupExamWithAi(token, payload);
            repo.postSuccess(cb, res);
        });
    }

    private void showAiReviewDialog(@NonNull EveAdminModels.AiExamLookupResult result) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        android.widget.ScrollView scroll = new android.widget.ScrollView(act);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(8), dp(18), dp(8));
        scroll.addView(body);

        // 1. Honest Verification Status Chip (synced with Pack 18.1 backend)
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        TextView verChip = new TextView(act);
        verChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        verChip.setTypeface(AndroidUtilities.bold());
        verChip.setPadding(dp(10), dp(6), dp(10), dp(6));
        String chipLabel = EveAdminExamEditorHelper.formatVerificationBadgeLabel(
                result.verificationStatus, result.captureMethod);
        if ("verified_official".equals(result.verificationStatus)) {
            verChip.setText(chipLabel);
            verChip.setTextColor(green);
            verChip.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(green, 0.14f)));
        } else if ("admin_uploaded".equals(result.verificationStatus)) {
            verChip.setText(chipLabel);
            verChip.setTextColor(blue);
            verChip.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(blue, 0.14f)));
        } else {
            verChip.setText("\u26a0 " + chipLabel);
            verChip.setTextColor(orange);
            verChip.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.14f)));
        }
        body.addView(verChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        if (!result.failureReason.isEmpty()) {
            TextView failTv = new TextView(act);
            failTv.setText(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(result.failureReason));
            failTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            failTv.setTextColor(orange);
            body.addView(failTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
        }

        if (!result.verificationWarning.isEmpty()) {
            TextView warn = new TextView(act);
            warn.setText(result.verificationWarning);
            warn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            warn.setTextColor(orange);
            body.addView(warn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        if (result.groundingUnavailable) {
            TextView msgTv = new TextView(act);
            msgTv.setText(result.message.isEmpty()
                    ? "Live search grounding is unavailable on this key. Paste an official URL or upload a notification PDF."
                    : result.message);
            msgTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            msgTv.setTextColor(black);
            body.addView(msgTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        } else {
            // 2. Duplicate warning banner
            if (result.existingMatch != null && !result.existingMatch.name.isEmpty()) {
                TextView dupBanner = new TextView(act);
                dupBanner.setText("\u26a0 Exam already exists: \"" + result.existingMatch.name + "\" — update existing or create new?");
                dupBanner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                dupBanner.setTypeface(AndroidUtilities.bold());
                dupBanner.setTextColor(orange);
                dupBanner.setPadding(dp(10), dp(8), dp(10), dp(8));
                dupBanner.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.14f)));
                body.addView(dupBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
            }

            // 3. Scanned/garbled PDF warning
            if (result.scannedOrGarbled) {
                TextView scanWarn = new TextView(act);
                scanWarn.setText("\u26a0 Scanned or legacy-font PDF detected — verify marks & fractions carefully.");
                scanWarn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                scanWarn.setTextColor(orange);
                scanWarn.setPadding(dp(10), dp(7), dp(10), dp(7));
                scanWarn.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.12f)));
                body.addView(scanWarn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
            }

            // 4. Advisory 5th Option Chip (Option B: kept OFF by default!)
            if (result.advisoryFifthOptionSuggested) {
                String advText = "\u26a0 Board uses 5th option E (kept OFF by default)";
                if (!result.advisoryFifthOptionReason.isEmpty()) {
                    advText += "\n" + result.advisoryFifthOptionReason;
                }
                TextView advChip = new TextView(act);
                advChip.setText(advText);
                advChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                advChip.setTextColor(orange);
                advChip.setPadding(dp(10), dp(8), dp(10), dp(8));
                advChip.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.12f)));
                body.addView(advChip, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
            }

            // 5. Core summary card
            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.setBackground(Theme.createRoundRectDrawable(dp(10), grayBg));

            TextView nameTv = new TextView(act);
            nameTv.setText(result.officialName);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            nameTv.setTypeface(AndroidUtilities.bold());
            nameTv.setTextColor(black);
            card.addView(nameTv);

            String boardLine = (result.conductingBoard.isEmpty() ? "" : result.conductingBoard + " \u00b7 ") + result.category;
            if (result.officialYear > 0) boardLine += " \u00b7 " + result.officialYear;
            TextView boardTv = new TextView(act);
            boardTv.setText(boardLine);
            boardTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            boardTv.setTextColor(gray);
            card.addView(boardTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 6));

            String stats = result.questionCount + " Qs \u00b7 "
                    + EveAdminModels.MarkingRules.formatCompactNumber(result.totalMarks) + " marks \u00b7 "
                    + result.timeLimitMinutes + " min\n"
                    + "Marking: +" + result.marksPerQuestion + " / -" + result.negativeMarkFraction
                    + (result.isBundle && !result.subExams.isEmpty()
                    ? "\nBundle: " + result.subExams.size() + " papers"
                    : "\nSingle paper")
                    + (result.sections.isEmpty() ? "" : " \u00b7 " + result.sections.size() + " sections");
            TextView statsTv = new TextView(act);
            statsTv.setText(stats);
            statsTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            statsTv.setTextColor(black);
            card.addView(statsTv);

            if (result.isBundle && !result.subExams.isEmpty()) {
                StringBuilder subSb = new StringBuilder();
                for (int i = 0; i < result.subExams.size(); i++) {
                    EveAdminModels.AiExamSubPaper sub = result.subExams.get(i);
                    if (i > 0) subSb.append("\n");
                    subSb.append("\u2022 ").append(sub.examName)
                            .append(" (").append(sub.questionCount).append("Q, ")
                            .append(EveAdminModels.MarkingRules.formatCompactNumber(sub.totalMarks)).append("m, ")
                            .append(sub.timeLimitMinutes).append("m, +").append(sub.marksPerQuestion)
                            .append("/-").append(sub.negativeMarkFraction).append(")");
                }
                TextView subTv = new TextView(act);
                subTv.setText(subSb.toString());
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                subTv.setTextColor(gray);
                card.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
            }
            body.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            // 6. Clickable source URLs
            if (!result.sourceUrls.isEmpty()) {
                TextView srcHeader = new TextView(act);
                srcHeader.setText("Source URLs (tap to open):");
                srcHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                srcHeader.setTypeface(AndroidUtilities.bold());
                srcHeader.setTextColor(gray);
                body.addView(srcHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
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
            }
        }

        TextView meta = new TextView(act);
        meta.setText("Cutoffs left blank by design \u00b7 Model: "
                + (result.modelUsed.isEmpty() ? "gemini" : result.modelUsed)
                + (result.cached ? " (cached)" : " (live)"));
        meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        meta.setTextColor(gray);
        body.addView(meta, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(act, rp)
                .setTitle("AI Exam Review & Apply")
                .setView(scroll)
                .setNegativeButton("Close", null);
        if (!result.groundingUnavailable && !result.officialName.isEmpty()) {
            if (EveAdminExamEditorHelper.shouldRequireIndividualPaperSelection(result)) {
                builder.setPositiveButton("Select Paper", (d, w) -> showAiSubPaperPicker(result));
            } else {
                builder.setPositiveButton("1-Tap Apply to Form", (d, w) -> applyAiExamLookup(result));
            }
        }
        builder.show();
    }

    /** R1: Present independent paper candidates for multi-paper AI lookup results (no aggregate parent apply). */
    private void showAiSubPaperPicker(@NonNull EveAdminModels.AiExamLookupResult result) {
        Activity act = getParentActivity();
        if (act == null || destroyed || result.subExams.isEmpty()) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView noteTv = new TextView(act);
        noteTv.setText(LocaleController.getString(R.string.EveMultiPaperAggregateBlocked));
        noteTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        noteTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        container.addView(noteTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout listContainer = new LinearLayout(act);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog[] holder = new AlertDialog[1];
        for (final EveAdminModels.AiExamSubPaper sub : result.subExams) {
            if (sub == null) continue;
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(10), dp(10), dp(10), dp(10));
            row.setBackground(Theme.getSelectorDrawable(false));

            TextView titleTv = new TextView(act);
            String label = !sub.examName.isEmpty() ? sub.examName : sub.paper;
            if (!sub.subject.isEmpty() && !label.toLowerCase(Locale.US).contains(sub.subject.toLowerCase(Locale.US))) {
                label = label + " \u2014 " + sub.subject;
            }
            titleTv.setText(label);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            row.addView(titleTv);

            String meta = sub.totalsUnknown
                    ? "Totals unverified \u2014 review manually"
                    : (sub.questionCount + " Qs \u00b7 "
                        + EveAdminModels.MarkingRules.formatCompactNumber(sub.totalMarks) + " marks \u00b7 "
                        + sub.timeLimitMinutes + " min"
                        + (sub.hasExplicitNegativeMark ? " \u00b7 -" + sub.negativeMarkFraction : ""));
            if (!sub.stage.isEmpty()) meta = sub.stage + " \u00b7 " + meta;
            TextView subTv = new TextView(act);
            subTv.setText(meta);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            subTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
            row.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (destroyed) return;
                applyAiExamSubPaper(result, sub);
            });
            listContainer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        android.widget.ScrollView sv = new android.widget.ScrollView(act);
        sv.addView(listContainer);
        container.addView(sv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, Math.min(dp(340), dp(72 * Math.min(result.subExams.size(), 5)))));

        AlertDialog dialog = new AlertDialog.Builder(act, rp)
                .setTitle(LocaleController.getString(R.string.EveMultiPaperSelectTitle))
                .setView(container)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        holder[0] = dialog;
        dialog.show();
    }

    /** R1/R2: Bind strictly ONE chosen paper's credentials & identity; never aggregate parent/sibling data. */
    public void applyAiExamSubPaper(
            @NonNull EveAdminModels.AiExamLookupResult parentResult,
            @NonNull EveAdminModels.AiExamSubPaper paper) {
        EveAdminExamEditorHelper.SinglePaperCredentials creds =
                EveAdminExamEditorHelper.buildSinglePaperCredentials(parentResult, paper);
        selectionGeneration++;
        stagedPdfSeq++;
        lastMultiPaperLookupResult = parentResult;
        availablePaperCandidates.clear();
        availablePaperCandidates.addAll(parentResult.subExams);
        availableDiscoveryPapers.clear();
        for (EveAdminModels.AiExamSubPaper cand : parentResult.subExams) {
            String lbl = !cand.examName.isEmpty() ? cand.examName : cand.paper;
            if (!lbl.isEmpty() && !availableDiscoveryPapers.contains(lbl)) {
                availableDiscoveryPapers.add(lbl);
            }
        }
        availableDiscoverySubjects.clear();
        for (EveAdminModels.AiExamSubPaper cand : parentResult.subExams) {
            if (!cand.subject.isEmpty() && !availableDiscoverySubjects.contains(cand.subject)) {
                availableDiscoverySubjects.add(cand.subject);
            }
        }

        suppressDraftSave = true;
        suppressSuggestSearch = true;
        suppressTimeSync = true;
        try {
            linkedExamActive = true;
            linkedOfficialName = creds.officialName;
            linkedConductingBoard = creds.conductingBoard;
            linkedVerificationStatus = "unverified";
            linkedCaptureMethod = creds.captureMethod;
            linkedOfficialVerified = false;

            selectedDepartment = creds.department;
            selectedPost = creds.post;
            selectedLevel = creds.level;
            selectedStage = creds.stage;
            selectedPaper = creds.paper;
            selectedPaperRole = creds.paperRole;
            selectedSubject = creds.subject;
            selectedSectionLabel = creds.sectionLabel;
            selectedOfficialYear = creds.officialYear;
            stagedSyllabusPageRange = creds.syllabusPageRange;
            activeBundleSubExams.clear();

            if (nameInput != null && !isFieldManual("name") && !creds.displayName.isEmpty()) {
                lastAutoFilledName = creds.displayName;
                nameInput.setText(creds.displayName);
                markFieldOwner("name", "auto");
                EditTextBoldCursor et = nameInput.getEditText();
                if (et != null) et.setSelection(et.length());
            }
            if (!isFieldManual("category") && !creds.category.isEmpty()) {
                if (categoryInput != null) categoryInput.setText(creds.category);
                else initialCategory = creds.category;
                markFieldOwner("category", "auto");
            }
            if (!isFieldManual("minutes") && minutesInput != null) {
                if (creds.isUntimed) {
                    baseTimeLimitMinutes = 0;
                    minutesInput.setText("0");
                    markFieldOwner("minutes", "auto");
                } else if (creds.timeLimitMinutes > 0) {
                    baseTimeLimitMinutes = Math.max(1, Math.min(600, creds.timeLimitMinutes));
                    minutesInput.setText(String.valueOf(baseTimeLimitMinutes));
                    markFieldOwner("minutes", "auto");
                } else {
                    minutesInput.setText("");
                    markFieldOwner("minutes", "none");
                }
            }
            if (creds.hasExplicitOmrExtraMinutes) {
                omrExtraMinutesValue = Math.max(0, Math.min(60, creds.omrFifthOptionExtraMinutes));
            } else if (creds.advisoryFifthOptionSuggested && omrExtraMinutesValue <= 0) {
                omrExtraMinutesValue = 10;
            }
            if (extraMinutesInput != null) {
                extraMinutesInput.setText(creds.hasExplicitOmrExtraMinutes || omrExtraMinutesValue > 0
                        ? String.valueOf(omrExtraMinutesValue)
                        : "");
            }
            omrFifthOptionEnabled = false;
            if (omrToggleCell != null) omrToggleCell.setChecked(false);
            if (omrContainer != null) omrContainer.setVisibility(View.GONE);

            if (!isFieldManual("count") && countInput != null) {
                if (creds.questionCount > 0) {
                    countInput.setText(String.valueOf(creds.questionCount));
                    markFieldOwner("count", "auto");
                } else {
                    countInput.setText("");
                    markFieldOwner("count", "none");
                }
            }
            if (!isFieldManual("totalMarks") && totalMarksInput != null) {
                if (creds.totalMarks > 0.0) {
                    totalMarksInput.setText(EveAdminModels.MarkingRules.formatCompactNumber(creds.totalMarks));
                    markFieldOwner("totalMarks", "auto");
                } else {
                    totalMarksInput.setText("");
                    markFieldOwner("totalMarks", "none");
                }
            }
            if (!isFieldManual("neg")) {
                if (creds.negativeMarkUnknown || EveAdminExamEditorHelper.isUnresolvedPenalty(creds.negativeMarkFraction)) {
                    negativeMarkUnresolved = true;
                    customNegVisible = false;
                    selectedNeg = "";
                    if (customNegInput != null) customNegInput.setText("");
                    if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                    markFieldOwner("neg", "none");
                } else {
                    String negTxt = creds.negativeMarkFraction.trim();
                    negativeMarkUnresolved = false;
                    if (isPresetValue(NEG_PRESETS, negTxt)) {
                        customNegVisible = false;
                        selectedNeg = negTxt;
                        if (customNegInput != null) customNegInput.setText("");
                        if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                    } else {
                        customNegVisible = true;
                        selectedNeg = negTxt;
                        if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
                        if (customNegInput != null) customNegInput.setText(negTxt);
                    }
                    markFieldOwner("neg", "auto");
                }
            }

            if (!isFieldManual("sections")) {
                sections.clear();
                if (!creds.sections.isEmpty()) {
                    sections.addAll(creds.sections);
                    expandSections = true;
                    markFieldOwner("sections", "auto");
                } else {
                    markFieldOwner("sections", "none");
                }
            }

            // R31: Never populate syllabusUrlInput with a bare website homepage.
            String targetUrl = EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(
                    creds.officialSyllabusUrl, creds.officialWebsiteUrl);
            if (!isFieldProtectedFromAi("syllabusUrl") && syllabusUrlInput != null) {
                syllabusUrlInput.setText(targetUrl);
                markFieldOwner("syllabusUrl", targetUrl.isEmpty() ? "none" : "auto");
                if (!targetUrl.isEmpty()) expandSyllabus = true;
            }
            if (!isFieldProtectedFromAi("syllabusOutline") && syllabusOutlineInput != null) {
                syllabusOutlineInput.setText(creds.syllabusOutline);
                lastAutoFilledOutline = creds.syllabusOutline;
                markFieldOwner("syllabusOutline", creds.syllabusOutline.isEmpty() ? "none" : "auto");
                if (!creds.syllabusOutline.isEmpty()) expandSyllabus = true;
            }
            if (!isFieldManual("prompt") && promptInput != null) {
                promptInput.setText(creds.instructions);
                lastAutoFilledPrompt = creds.instructions;
                markFieldOwner("prompt", creds.instructions.isEmpty() ? "none" : "auto");
            }
            if (!isFieldManual("officialYear")) {
                initialOfficialYear = creds.officialYear >= 1990 ? String.valueOf(creds.officialYear) : "";
                if (officialYearInput != null) officialYearInput.setText(initialOfficialYear);
            }
            cutoffMode = "off";
            expandCutoffs = false;
            expandOfficialCutoffs = false;
            applyCutoffsToInputs(Collections.emptyMap(), manualCutoffInputs, true);
            applyCutoffsToInputs(Collections.emptyMap(), officialCutoffInputs, true);
            discardStagedSyllabusPdf(false);
            // R8: Re-apply the NEWLY SELECTED paper's page range AFTER discardStagedSyllabusPdf(false) resets it.
            stagedSyllabusPageRange = creds.syllabusPageRange;
        } finally {
            suppressTimeSync = false;
            suppressDraftSave = false;
            suppressSuggestSearch = false;
        }

        Theme.ResourcesProvider rp = getResourceProvider();
        updateLinkedCredentialBar();
        updateOmrTimeBreakdownUi();
        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
        clearCutoffErrors();
        syncDoneButtonState();
        refreshAvatarPreview();
        refreshCutoffSanityHint();
        refreshLiveSummary();
        updateList();
        persistDraftSafely();

        if (mode == MODE_CREATE_EXAM) {
            List<String> mergedSources = new ArrayList<>(creds.sourceUrls);
            for (EveAdminModels.AiDocumentCandidate dc : creds.documentCandidates) {
                if (dc != null && !dc.url.isEmpty() && !mergedSources.contains(dc.url)) {
                    mergedSources.add(dc.url);
                }
            }
            String effectiveTargetName = !creds.officialName.isEmpty() ? creds.officialName : creds.displayName;
            if (!effectiveTargetName.isEmpty() || !creds.officialSyllabusUrl.isEmpty() || !mergedSources.isEmpty()) {
                startStageOfficialSyllabusPdf(
                        creds.officialSyllabusUrl,
                        creds.officialWebsiteUrl,
                        creds.displayName,
                        mergedSources,
                        effectiveTargetName,
                        null);
            }
        }
        if (BulletinFactory.canShowBulletin(this)) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.contact_check,
                    "Applied paper: " + creds.displayName + " (not saved yet \u2014 review & tap Save)").show();
        }
    }

    public void applyAiExamLookup(@NonNull EveAdminModels.AiExamLookupResult result) {
        // R1: Multi-paper AI lookups MUST require explicit individual paper selection — never apply parent aggregates.
        if (EveAdminExamEditorHelper.shouldRequireIndividualPaperSelection(result)) {
            lastMultiPaperLookupResult = result;
            availablePaperCandidates.clear();
            availablePaperCandidates.addAll(result.subExams);
            availableDiscoveryPapers.clear();
            for (EveAdminModels.AiExamSubPaper cand : result.subExams) {
                String lbl = !cand.examName.isEmpty() ? cand.examName : cand.paper;
                if (!lbl.isEmpty() && !availableDiscoveryPapers.contains(lbl)) {
                    availableDiscoveryPapers.add(lbl);
                }
            }
            availableDiscoverySubjects.clear();
            for (EveAdminModels.AiExamSubPaper cand : result.subExams) {
                if (!cand.subject.isEmpty() && !availableDiscoverySubjects.contains(cand.subject)) {
                    availableDiscoverySubjects.add(cand.subject);
                }
            }
            if (mode == MODE_CREATE_EXAM && !result.officialName.isEmpty()) {
                linkedExamActive = true;
                linkedOfficialName = result.officialName;
                linkedConductingBoard = result.conductingBoard;
                linkedVerificationStatus = "unverified";
                linkedOfficialVerified = false;
                updateLinkedCredentialBar();
            }
            showAiSubPaperPicker(result);
            return;
        }
        lastMultiPaperLookupResult = null;
        availablePaperCandidates.clear();
        String prevAutoName = lastAutoFilledName;
        String currentDisplay = (nameInput != null && nameInput.getText() != null)
                ? nameInput.getText().toString().trim()
                : "";
        // R9: Compare full canonical identity using actual incoming dimensions (never empty placeholders).
        boolean hasCurrentIdentity = linkedExamActive && !linkedOfficialName.isEmpty() && !result.officialName.isEmpty();
        boolean isSameLooseIdentity = !hasCurrentIdentity
                || EveExamDiscoveryCoordinator.isSameCanonicalIdentity(
                        linkedConductingBoard, linkedOfficialName, selectedDepartment,
                        selectedPost, selectedLevel, selectedStage,
                        selectedPaper, selectedSubject, selectedOfficialYear,
                        result.conductingBoard, result.officialName, result.department,
                        result.post, result.level, result.stage,
                        result.paper, result.subject, result.officialYear);
        boolean isStrictCompatible = !hasCurrentIdentity
                || EveExamDiscoveryCoordinator.isStrictCanonicalIdentityCompatible(
                        linkedConductingBoard, linkedOfficialName, selectedDepartment,
                        selectedPost, selectedLevel, selectedStage,
                        selectedPaper, selectedSubject, selectedOfficialYear,
                        result.conductingBoard, result.officialName, result.department,
                        result.post, result.level, result.stage,
                        result.paper, result.subject, result.officialYear);
        boolean isDifferentExamIdentity = hasCurrentIdentity && !isSameLooseIdentity;
        // R9: Invalidate old identity state, attachments, instructions, selections, page ranges, and
        // pending fallback buffers BEFORE binding the newly received examination identity!
        if (isDifferentExamIdentity) {
            selectionGeneration++;
            stagedPdfSeq++;
            selectedDepartment = "";
            selectedPost = "";
            selectedLevel = "";
            selectedStage = "";
            selectedPaper = "";
            selectedPaperRole = "";
            selectedSubject = "";
            selectedSectionLabel = "";
            selectedOfficialYear = 0;
            stagedSyllabusPageRange = "";
            availableDiscoveryPapers.clear();
            availableDiscoverySubjects.clear();
            pendingDeviceFallbackOfficialUrl = null;
            pendingDeviceFallbackPdfBytes = null;
            discardStagedSyllabusPdf(false);
        }
        boolean shouldSetShortName = !result.officialName.isEmpty()
                && !isFieldManual("name")
                && (currentDisplay.isEmpty()
                    || currentDisplay.equals(prevAutoName)
                    || currentDisplay.equals(result.officialName)
                    || !linkedExamActive
                    || isDifferentExamIdentity);

        // S2C R1: Never auto-aggregate multi-paper bundle totals for single-paper AI lookup creation.
        int appliedQuestionCount = result.questionCount > 0 ? result.questionCount : 0;
        double appliedTotalMarks = result.totalMarks > 0.0 ? result.totalMarks : 0.0;
        int appliedBaseMinutes = result.isUntimed
                ? 0
                : (result.baseTimeLimitMinutes > 0
                        ? result.baseTimeLimitMinutes
                        : (result.timeLimitMinutes > 0 ? result.timeLimitMinutes : 0));

        suppressDraftSave = true;
        suppressSuggestSearch = true;
        suppressTimeSync = true;
        try {
            if (mode == MODE_CREATE_EXAM && !result.officialName.isEmpty()) {
                linkedExamActive = true;
                linkedOfficialName = result.officialName;
                linkedConductingBoard = result.conductingBoard;
                // Lookup metadata alone never grants authoritative verified_official badge (requires verified Vault doc).
                if (!isStrictCompatible || isDifferentExamIdentity || !"verified_official".equals(stagedVerificationStatus)) {
                    linkedVerificationStatus = "unverified";
                    linkedOfficialVerified = false;
                }
                linkedCaptureMethod = result.captureMethod;
            }
            if (!result.department.isEmpty() && (isDifferentExamIdentity || selectedDepartment.isEmpty())) selectedDepartment = result.department;
            if (!result.post.isEmpty() && (isDifferentExamIdentity || selectedPost.isEmpty())) selectedPost = result.post;
            if (!result.level.isEmpty() && (isDifferentExamIdentity || selectedLevel.isEmpty())) selectedLevel = result.level;
            if (!result.stage.isEmpty() && (isDifferentExamIdentity || selectedStage.isEmpty())) selectedStage = result.stage;
            if (!result.paper.isEmpty() && (isDifferentExamIdentity || selectedPaper.isEmpty())) selectedPaper = result.paper;
            if (!result.paperRole.isEmpty() && (isDifferentExamIdentity || selectedPaperRole.isEmpty())) selectedPaperRole = result.paperRole;
            if (!result.subject.isEmpty() && (isDifferentExamIdentity || selectedSubject.isEmpty())) selectedSubject = result.subject;
            if (!result.sectionLabel.isEmpty() && (isDifferentExamIdentity || selectedSectionLabel.isEmpty())) selectedSectionLabel = result.sectionLabel;
            if (result.officialYear >= 1990 && (isDifferentExamIdentity || selectedOfficialYear <= 0)) selectedOfficialYear = result.officialYear;
            if (!result.syllabusPageRange.isEmpty() && (isDifferentExamIdentity || stagedSyllabusPageRange.isEmpty())) {
                stagedSyllabusPageRange = result.syllabusPageRange;
            }
            if (!result.availablePapers.isEmpty()) {
                availableDiscoveryPapers.clear();
                availableDiscoveryPapers.addAll(result.availablePapers);
            }
            if (!result.availableSubjects.isEmpty()) {
                availableDiscoverySubjects.clear();
                availableDiscoverySubjects.addAll(result.availableSubjects);
            }
            if (!isFieldProtectedFromAi("prompt") && promptInput != null && !result.instructions.isEmpty() && (isDifferentExamIdentity || TextUtils.isEmpty(textOr(promptInput, "")))) {
                promptInput.setText(result.instructions);
                lastAutoFilledPrompt = result.instructions;
                markFieldOwner("prompt", "auto");
            }
            if (nameInput != null && shouldSetShortName) {
                String shortName = EveAdminExamEditorHelper.suggestShortDisplayName(result.officialName);
                lastAutoFilledName = shortName;
                nameInput.setText(shortName);
                markFieldOwner("name", "auto");
                EditTextBoldCursor et = nameInput.getEditText();
                if (et != null) et.setSelection(et.length());
            }
            if (!isFieldProtectedFromAi("category") && !result.category.isEmpty()) {
                if (categoryInput != null) {
                    categoryInput.setText(result.category);
                } else {
                    initialCategory = result.category;
                }
                markFieldOwner("category", "auto");
            }

            // Pack 10A / R3 / R4: Protect BOTH manual edits (incl. clears) AND verified PDF values from late AI.
            if (!isFieldProtectedFromAi("minutes")) {
                if (result.isUntimed) {
                    baseTimeLimitMinutes = 0;
                    if (minutesInput != null) {
                        minutesInput.setText("0");
                    }
                    markFieldOwner("minutes", "auto");
                } else if (appliedBaseMinutes > 0) {
                    baseTimeLimitMinutes = Math.max(1, Math.min(600, appliedBaseMinutes));
                    if (minutesInput != null) {
                        minutesInput.setText(String.valueOf(baseTimeLimitMinutes));
                    }
                    markFieldOwner("minutes", "auto");
                } else if (isDifferentExamIdentity && minutesInput != null) {
                    minutesInput.setText("");
                    markFieldOwner("minutes", "none");
                }
            }
            if (result.hasExplicitOmrExtraMinutes) {
                omrExtraMinutesValue = Math.max(0, Math.min(60, result.omrFifthOptionExtraMinutes));
            } else if (result.advisoryFifthOptionSuggested && omrExtraMinutesValue <= 0) {
                omrExtraMinutesValue = 10;
            }
            if (extraMinutesInput != null) {
                extraMinutesInput.setText(result.hasExplicitOmrExtraMinutes || omrExtraMinutesValue > 0
                        ? String.valueOf(omrExtraMinutesValue)
                        : "");
            }
            omrFifthOptionEnabled = false;
            if (omrToggleCell != null) omrToggleCell.setChecked(false);
            if (omrContainer != null) omrContainer.setVisibility(View.GONE);

            // Pack 10A / S2C R2 / R4: Never leave stale 25/25 defaults; protect manual & verified PDF values from late AI.
            if (!isFieldProtectedFromAi("count") && countInput != null) {
                if (appliedQuestionCount > 0) {
                    countInput.setText(String.valueOf(appliedQuestionCount));
                    markFieldOwner("count", "auto");
                } else {
                    countInput.setText("");
                    markFieldOwner("count", "none");
                }
            }
            if (!isFieldProtectedFromAi("totalMarks") && totalMarksInput != null) {
                if (appliedTotalMarks > 0.0) {
                    totalMarksInput.setText(EveAdminModels.MarkingRules.formatCompactNumber(appliedTotalMarks));
                    markFieldOwner("totalMarks", "auto");
                } else {
                    totalMarksInput.setText("");
                    markFieldOwner("totalMarks", "none");
                }
            }

            // S2C R9 #1 & #4 / R4: Unknown negativeMarkFraction stays unresolved; protect manual & verified PDF values.
            if (!isFieldProtectedFromAi("neg")) {
                if (result.negativeMarkUnknown || EveAdminExamEditorHelper.isUnresolvedPenalty(result.negativeMarkFraction)) {
                    negativeMarkUnresolved = true;
                    customNegVisible = false;
                    selectedNeg = "";
                    if (customNegInput != null) customNegInput.setText("");
                    if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                    markFieldOwner("neg", "none");
                } else {
                    String negTxt = result.negativeMarkFraction.trim();
                    negativeMarkUnresolved = false;
                    if (isPresetValue(NEG_PRESETS, negTxt)) {
                        customNegVisible = false;
                        selectedNeg = negTxt;
                        if (customNegInput != null) customNegInput.setText("");
                        if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                    } else {
                        customNegVisible = true;
                        selectedNeg = negTxt;
                        if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
                        if (customNegInput != null) customNegInput.setText(negTxt);
                    }
                    markFieldOwner("neg", "auto");
                }
            }

            // R31: Never populate syllabusUrlInput with a bare website homepage.
            String targetUrl = EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(
                    result.officialSyllabusUrl, result.officialWebsiteUrl);
            if (!isFieldProtectedFromAi("syllabusUrl") && syllabusUrlInput != null) {
                if (!targetUrl.isEmpty()) {
                    syllabusUrlInput.setText(targetUrl);
                    markFieldOwner("syllabusUrl", "auto");
                    expandSyllabus = true;
                } else if (isDifferentExamIdentity) {
                    syllabusUrlInput.setText("");
                    markFieldOwner("syllabusUrl", "none");
                }
            }

            if (isDifferentExamIdentity && !isFieldProtectedFromAi("prompt") && promptInput != null) {
                promptInput.setText("");
                lastAutoFilledPrompt = "";
                markFieldOwner("prompt", "none");
            }

            if (!isFieldProtectedFromAi("sections")) {
                sections.clear();
                List<EveAdminModels.ExamSectionItem> mappedSections = result.toExamSections();
                if (!mappedSections.isEmpty()) {
                    sections.addAll(mappedSections);
                    expandSections = true;
                }
            }

            // S2C R1: Selecting one paper creates EXACTLY ONE examination. Never auto-populate bundle subExams from AI lookup.
            activeBundleSubExams.clear();

            String resolvedOutline = result.syllabusOutline != null ? result.syllabusOutline.trim() : "";
            if (!isFieldProtectedFromAi("syllabusOutline") && syllabusOutlineInput != null) {
                if (!resolvedOutline.isEmpty()) {
                    syllabusOutlineInput.setText(resolvedOutline);
                    lastAutoFilledOutline = resolvedOutline;
                    markFieldOwner("syllabusOutline", "auto");
                    expandSyllabus = true;
                } else if (isDifferentExamIdentity) {
                    syllabusOutlineInput.setText("");
                    lastAutoFilledOutline = "";
                    markFieldOwner("syllabusOutline", "none");
                }
            }

            // Zero cutoffs by design
            cutoffMode = "off";
            expandCutoffs = false;
            expandOfficialCutoffs = false;
            initialOfficialYear = "";
            if (officialYearInput != null) officialYearInput.setText("");
            applyCutoffsToInputs(Collections.emptyMap(), manualCutoffInputs, true);
            applyCutoffsToInputs(Collections.emptyMap(), officialCutoffInputs, true);
        } finally {
            suppressTimeSync = false;
            suppressDraftSave = false;
            suppressSuggestSearch = false;
        }

        Theme.ResourcesProvider rp = getResourceProvider();
        updateLinkedCredentialBar();
        updateOmrTimeBreakdownUi();
        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
        clearCutoffErrors();
        syncDoneButtonState();
        refreshAvatarPreview();
        refreshCutoffSanityHint();
        refreshLiveSummary();
        updateList();
        persistDraftSafely();

        // S2C R6 / R31 / R34: Unlock name-only official discovery without clobbering an already-attached/in-flight
        // parallel discovery for the SAME examination identity when enrichment arrives late.
        if (mode == MODE_CREATE_EXAM) {
            // Consume and clear temporary device fallback bytes unconditionally (R13)
            final byte[] fallbackBytesSnapshot = pendingDeviceFallbackPdfBytes;
            final String fallbackUrlSnapshot = pendingDeviceFallbackOfficialUrl;
            pendingDeviceFallbackOfficialUrl = null;
            pendingDeviceFallbackPdfBytes = null;

            String sylCandidate = EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(
                    result.officialSyllabusUrl, result.officialWebsiteUrl);
            String webCandidate = !result.officialWebsiteUrl.isEmpty() ? result.officialWebsiteUrl : "";
            List<String> srcList = new ArrayList<>();
            if (!sylCandidate.isEmpty()) srcList.add(sylCandidate);
            // R5: Wire structured documentCandidates directly into official discovery/staging candidate list.
            if (result.documentCandidates != null) {
                for (EveAdminModels.AiDocumentCandidate dc : result.documentCandidates) {
                    if (dc == null || dc.url.isEmpty()) continue;
                    if (!srcList.contains(dc.url)) {
                        srcList.add(dc.url);
                    }
                    if (sylCandidate.isEmpty() && EveExamDiscoveryCoordinator.isDirectDocumentUrl(dc.url)) {
                        sylCandidate = dc.url;
                    }
                }
            }
            if (!webCandidate.isEmpty() && !srcList.contains(webCandidate)) srcList.add(webCandidate);
            if (result.sourceUrls != null) {
                for (String su : result.sourceUrls) {
                    if (su != null && !su.trim().isEmpty() && !srcList.contains(su.trim())) {
                        srcList.add(su.trim());
                    }
                }
            }
            if (sylCandidate.isEmpty() && fallbackUrlSnapshot != null
                    && !EveExamDiscoveryCoordinator.isBareHomepageUrl(fallbackUrlSnapshot)) {
                sylCandidate = fallbackUrlSnapshot;
                if (!srcList.contains(sylCandidate)) srcList.add(0, sylCandidate);
            }
            String shortName = EveAdminExamEditorHelper.suggestShortDisplayName(result.officialName);
            String effectiveTargetName = !result.officialName.isEmpty() ? result.officialName : shortName;
            // R6: Do NOT suppress a late direct PDF candidate when current in-flight staging was homepage/name-only
            // (|u= empty), while still protecting already-verified compatible attachments and deduplicating identical keys.
            boolean hasVerifiedCompatibleAttachment = !isDifferentExamIdentity
                    && !stagedSyllabusUrl.isEmpty()
                    && "verified_official".equals(stagedVerificationStatus);
            boolean hasDirectPdfCandidate = !sylCandidate.isEmpty()
                    && EveExamDiscoveryCoordinator.isDirectDocumentUrl(sylCandidate);
            boolean currentStagingIsHomepageOnly = stagedInFlightKey.endsWith("|u=");
            boolean shouldAllowLateUpgrade = hasDirectPdfCandidate && currentStagingIsHomepageOnly && !hasVerifiedCompatibleAttachment;
            if ((!isDifferentExamIdentity && !shouldAllowLateUpgrade && (stagingSyllabusBusy || !stagedSyllabusUrl.isEmpty()))
                    && fallbackBytesSnapshot == null) {
                return;
            }
            if (!effectiveTargetName.isEmpty() || !srcList.isEmpty() || fallbackBytesSnapshot != null) {
                String primaryCand = sylCandidate;
                String candidateKey = buildCurrentIdentityRequest().buildRequestKey(effectiveTargetName, primaryCand);
                boolean sameAsStaged = !stagedSyllabusUrl.isEmpty() && candidateKey.equals(stagedInFlightKey);
                if (!sameAsStaged) {
                    startStageOfficialSyllabusPdf(
                            sylCandidate, webCandidate, shortName, srcList, effectiveTargetName, fallbackBytesSnapshot);
                }
            }
        } else {
            pendingDeviceFallbackOfficialUrl = null;
            pendingDeviceFallbackPdfBytes = null;
        }

        if (BulletinFactory.canShowBulletin(this)) {
            String msg = "Applied " + result.officialName + " (not saved yet \u2014 review & tap Save)";
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, msg).show();
        }
    }

    private void applyCutoffsToInputs(
            @NonNull Map<String, Double> source,
            @NonNull Map<String, EditTextBoldCursor> targetInputs,
            boolean clearMissing) {
        if (clearMissing) {
            for (EditTextBoldCursor et : targetInputs.values()) {
                if (et != null) et.setText("");
            }
        }
        for (Map.Entry<String, Double> entry : source.entrySet()) {
            String rawKey = entry.getKey();
            if (rawKey == null || entry.getValue() == null) continue;
            String canonical = "OBC".equalsIgnoreCase(rawKey) ? "OBC (NCL)" : rawKey;
            if (!containsCategoryIgnoreCase(cutoffCategories, canonical)) {
                cutoffCategories.add(canonical);
            }
            EditTextBoldCursor et = targetInputs.get(canonical);
            if (et != null) {
                et.setText(EveAdminModels.MarkingRules.formatCompactNumber(entry.getValue()));
            }
        }
        if (getParentActivity() != null && cutoffsCard != null && officialCutoffsCard != null) {
            Context ctx = cutoffsCard.getContext();
            Theme.ResourcesProvider rp = getResourceProvider();
            rebuildCutoffCardRows(ctx, rp, cutoffsCard, manualCutoffOutlines, manualCutoffInputs, true);
            rebuildCutoffCardRows(ctx, rp, officialCutoffsCard, officialCutoffOutlines, officialCutoffInputs, false);
        }
    }

    private void buildIdentityCard(
            Context context,
            SizeNotifierFrameLayout emojiParent,
            Theme.ResourcesProvider rp) {
        identityCard = new LinearLayout(context);
        identityCard.setOrientation(LinearLayout.VERTICAL);
        identityCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        // Inline Avatar + Name row
        LinearLayout topRow = new LinearLayout(context);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        avatarDrawable = new AvatarDrawable();
        avatarPreviewView = new BackupImageView(context);
        avatarPreviewView.setRoundRadius(dp(26));
        avatarPreviewView.setOnClickListener(v -> openAvatarPicker());
        topRow.addView(avatarPreviewView, LayoutHelper.createLinear(52, 52, 0, 0, 12, 0));

        String nameLabel = mode == MODE_CREATE_SUB_EXAM ? "Sub-Exam Name" : "Exam Name";
        String nameHint = mode == MODE_CREATE_SUB_EXAM
                ? "e.g. REET Level 1"
                : (mode == MODE_CREATE_EXAM
                        ? "Search exam (e.g. JEE, RAS, SSC)"
                        : "e.g. RPSC RAS Pre");
        nameOutline = new OutlineTextContainerView(context, rp);
        nameOutline.setText(nameLabel);
        nameInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                context, emojiParent, this, nameHint, initialName, false, EditTextEmoji.STYLE_FRAGMENT, rp);
        // Strip standalone tinted box so Exam Name matches Category's clean surface inside OutlineTextContainerView.
        nameInput.setBackground(null);
        nameInput.setPadding(0, 0, 0, 0);
        // Center Telegram emoji button vertically without STYLE_FRAGMENT's underline offset (bottomMargin=5dp).
        View emojiButtonChild = findEditTextEmojiButton(nameInput);
        if (emojiButtonChild != null) {
            emojiButtonChild.setLayoutParams(LayoutHelper.createFrame(
                    34, 34, Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, 2, 0));
        }
        EditTextBoldCursor innerName = nameInput.getEditText();
        if (innerName != null) {
            innerName.setSingleLine(true);
            innerName.setEllipsize(TextUtils.TruncateAt.END);
            innerName.setHideLine(true);
            innerName.setBackground(null);
            innerName.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp));
            innerName.setPadding(dp(16), dp(14), dp(4), dp(12));
            innerName.setLayoutParams(LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.START | Gravity.CENTER_VERTICAL, 0, 0, 38, 0));
            innerName.setOnFocusChangeListener((v, hasFocus) -> nameOutline.animateSelection(hasFocus ? 1f : 0f));
            innerName.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    if (!suppressDraftSave) {
                        markFieldOwner("name", "manual");
                    }
                    setFieldError(nameOutline, nameErrorView, "");
                    syncDoneButtonState();
                    refreshAvatarPreview();
                    persistDraftSafely();
                    if (mode == MODE_CREATE_EXAM) {
                        String curText = s != null ? s.toString() : "";
                        boolean hasText = curText.trim().length() > 0;
                        if (suggestClearBtn != null) {
                            suggestClearBtn.setVisibility(hasText ? View.VISIBLE : View.GONE);
                        }
                        syncNameFieldTrailingSpace();
                        if (!suppressSuggestSearch && !suppressDraftSave
                                && (!linkedExamActive || !hasText)
                                && EveAdminExamEditorHelper.shouldInvalidateIdentityOnNameEdit(
                                        linkedOfficialName, lastAutoFilledName, curText)) {
                            invalidateIdentityStateOnNameChange(curText);
                        }
                        if (!suppressSuggestSearch && !linkedExamActive) {
                            scheduleExamSuggest(curText);
                        }
                        boolean shouldShowTop = isTopSyllabusBarActive();
                        if (shouldShowTop != lastTopSyllabusBarVisible) {
                            lastTopSyllabusBarVisible = shouldShowTop;
                            if (shouldShowTop) {
                                expandSyllabus = true;
                            }
                            updateList();
                        }
                    }
                }
            });
            nameOutline.attachEditText(innerName);
        }
        nameOutline.addView(nameInput, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));
        if (mode == MODE_CREATE_EXAM) {
            suggestProgressView = new RadialProgressView(context, rp);
            suggestProgressView.setSize(dp(16));
            suggestProgressView.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
            suggestProgressView.setVisibility(View.GONE);
            nameOutline.addView(suggestProgressView, LayoutHelper.createFrame(
                    20, 20, Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, 42, 0));

            suggestClearBtn = new ImageView(context);
            suggestClearBtn.setImageResource(R.drawable.msg_close);
            suggestClearBtn.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, rp));
            suggestClearBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            suggestClearBtn.setContentDescription("Clear exam search");
            boolean initHasText = !TextUtils.isEmpty(initialName != null ? initialName.trim() : "");
            suggestClearBtn.setVisibility(initHasText ? View.VISIBLE : View.GONE);
            suggestClearBtn.setOnClickListener(v -> {
                cancelPendingSuggest();
                hideSuggestionsUi();
                setSuggestLoading(false);
                suppressSuggestSearch = true;
                try {
                    if (nameInput != null) {
                        nameInput.setText("");
                    }
                } finally {
                    suppressSuggestSearch = false;
                }
                if (suggestClearBtn != null) {
                    suggestClearBtn.setVisibility(View.GONE);
                }
                clearLinkedOfficialExam(false);
                syncNameFieldTrailingSpace();
            });
            nameOutline.addView(suggestClearBtn, LayoutHelper.createFrame(
                    30, 30, Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
            syncNameFieldTrailingSpace();
        }
        nameOutline.animateSelection(false, true, false);
        topRow.addView(nameOutline, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        identityCard.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        avatarHintView = new TextView(context);
        avatarHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        avatarHintView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp));
        avatarHintView.setText(mode == MODE_CREATE_EXAM
                ? "Type 2+ letters for live official suggestions \u00b7 Tap avatar to set DP"
                : "Tap avatar to pick photo or animated Telegram emoji DP");
        identityCard.addView(avatarHintView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 6));

        nameErrorView = makeErrorLabel(context, rp);
        identityCard.addView(nameErrorView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 6));

        if (mode == MODE_CREATE_EXAM) {
            linkedCredentialBar = new LinearLayout(context);
            linkedCredentialBar.setOrientation(LinearLayout.HORIZONTAL);
            linkedCredentialBar.setGravity(Gravity.CENTER_VERTICAL);
            linkedCredentialBar.setPadding(dp(10), dp(7), dp(8), dp(7));
            linkedCredentialBar.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp), 0.10f)));
            linkedCredentialBar.setVisibility(View.GONE);

            linkedCredentialTextView = new TextView(context);
            linkedCredentialTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            linkedCredentialTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            linkedCredentialTextView.setMaxLines(2);
            linkedCredentialTextView.setEllipsize(TextUtils.TruncateAt.END);
            linkedCredentialBar.addView(linkedCredentialTextView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            linkedCredentialSwitchBtn = new TextView(context);
            linkedCredentialSwitchBtn.setText("Switch \u00d7");
            linkedCredentialSwitchBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            linkedCredentialSwitchBtn.setTypeface(AndroidUtilities.bold());
            linkedCredentialSwitchBtn.setPadding(dp(10), dp(4), dp(8), dp(4));
            linkedCredentialSwitchBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            linkedCredentialSwitchBtn.setOnClickListener(v -> clearLinkedOfficialExam(true));
            linkedCredentialBar.addView(linkedCredentialSwitchBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));

            identityCard.addView(linkedCredentialBar, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            aiFillBannerContainer = new LinearLayout(context);
            aiFillBannerContainer.setOrientation(LinearLayout.VERTICAL);
            aiFillBannerContainer.setPadding(dp(12), dp(9), dp(10), dp(9));
            aiFillBannerContainer.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.12f)));
            aiFillBannerContainer.setVisibility(View.GONE);

            LinearLayout bannerTop = new LinearLayout(context);
            bannerTop.setOrientation(LinearLayout.HORIZONTAL);
            bannerTop.setGravity(Gravity.CENTER_VERTICAL);

            aiFillBannerTextView = new TextView(context);
            aiFillBannerTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            aiFillBannerTextView.setTypeface(AndroidUtilities.bold());
            aiFillBannerTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            bannerTop.addView(aiFillBannerTextView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            ImageView dismissBannerBtn = new ImageView(context);
            dismissBannerBtn.setImageResource(R.drawable.msg_close);
            dismissBannerBtn.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, rp));
            dismissBannerBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            dismissBannerBtn.setContentDescription("Dismiss status banner");
            dismissBannerBtn.setOnClickListener(v -> hideAiFillBanner());
            bannerTop.addView(dismissBannerBtn, LayoutHelper.createLinear(24, 24, 6, 0, 0, 0));
            aiFillBannerContainer.addView(bannerTop, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            aiFillBannerExtraView = new TextView(context);
            aiFillBannerExtraView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            aiFillBannerExtraView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));
            aiFillBannerExtraView.setVisibility(View.GONE);
            aiFillBannerContainer.addView(aiFillBannerExtraView, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

            identityCard.addView(aiFillBannerContainer, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            suggestStatusView = new TextView(context);
            suggestStatusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            suggestStatusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp));
            suggestStatusView.setVisibility(View.GONE);
            identityCard.addView(suggestStatusView, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 6));

            suggestionsContainer = new LinearLayout(context);
            suggestionsContainer.setOrientation(LinearLayout.VERTICAL);
            suggestionsContainer.setPadding(dp(6), dp(6), dp(6), dp(6));
            suggestionsContainer.setBackground(Theme.createRoundRectDrawable(
                    dp(12), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
            suggestionsContainer.setVisibility(View.GONE);
            identityCard.addView(suggestionsContainer, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        categoryOutline = new OutlineTextContainerView(context, rp);
        categoryOutline.setText("Category (Rajasthan, SSC, UPSC, Teaching, Railways)");
        categoryInput = createOutlinedEditText(
                context, categoryOutline, initialCategory, "e.g. Rajasthan",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, rp);
        categoryInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("category", "manual");
            }
            refreshLiveSummary();
            persistDraftSafely();
        }));
        identityCard.addView(categoryOutline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
    }

    // ---------- Pack 8C: Live Online-Only Exam Autocomplete Helpers ----------

    private void cancelPendingSuggest() {
        suggestRequestSeq++;
        onlineSearchRequestSeq++;
        onlineSearchHasRenderedResults = false;
        if (pendingSuggestRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(pendingSuggestRunnable);
            pendingSuggestRunnable = null;
        }
        if (pendingOnlineSearchRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(pendingOnlineSearchRunnable);
            pendingOnlineSearchRunnable = null;
        }
    }

    private void hideSuggestionsUi() {
        lastRenderedOnlineQuery = "";
        lastRenderedCatalogQuery = "";
        renderedExamCardCount = 0;
        if (suggestionsContainer != null) {
            suggestionsContainer.removeAllViews();
            suggestionsContainer.setVisibility(View.GONE);
        }
        if (suggestStatusView != null) {
            suggestStatusView.setText("");
            suggestStatusView.setVisibility(View.GONE);
        }
    }

    private void showSuggestStatus(@NonNull String text, boolean isError) {
        if (suggestStatusView == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        suggestStatusView.setText(text);
        suggestStatusView.setTextColor(Theme.getColor(
                isError ? Theme.key_color_orange : Theme.key_windowBackgroundWhiteGrayText2, rp));
        suggestStatusView.setVisibility(View.VISIBLE);
    }

    @Nullable
    private static View findEditTextEmojiButton(@Nullable EditTextEmoji editTextEmoji) {
        if (editTextEmoji == null) return null;
        for (int i = 0; i < editTextEmoji.getChildCount(); i++) {
            View child = editTextEmoji.getChildAt(i);
            if (child instanceof ImageView) {
                return child;
            }
        }
        return null;
    }

    private void syncNameFieldTrailingSpace() {
        if (mode != MODE_CREATE_EXAM || nameInput == null) return;
        boolean clearVisible = suggestClearBtn != null && suggestClearBtn.getVisibility() == View.VISIBLE;
        boolean loadingVisible = suggestProgressView != null && suggestProgressView.getVisibility() == View.VISIBLE;
        int nameRightMargin = dp(clearVisible ? 38 : 4);
        if (nameInput.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) nameInput.getLayoutParams();
            if (lp.rightMargin != nameRightMargin) {
                lp.rightMargin = nameRightMargin;
                nameInput.setLayoutParams(lp);
            }
        }
        if (suggestProgressView != null && suggestProgressView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams plp = (FrameLayout.LayoutParams) suggestProgressView.getLayoutParams();
            int spinnerRight = dp(clearVisible ? 78 : 42);
            if (plp.rightMargin != spinnerRight) {
                plp.rightMargin = spinnerRight;
                suggestProgressView.setLayoutParams(plp);
            }
        }
        EditTextBoldCursor innerName = nameInput.getEditText();
        if (innerName != null) {
            int endPad = loadingVisible ? dp(28) : dp(4);
            if (innerName.getPaddingRight() != endPad) {
                innerName.setPadding(dp(16), dp(14), endPad, dp(12));
            }
        }
    }

    private void setSuggestLoading(boolean loading) {
        if (suggestProgressView != null) {
            suggestProgressView.setVisibility(loading ? View.VISIBLE : View.GONE);
        }
        syncNameFieldTrailingSpace();
    }

    private void hideAiFillBanner() {
        if (aiFillBannerContainer != null) {
            aiFillBannerContainer.setVisibility(View.GONE);
        }
    }

    private void updateVerificationStatusAndRefreshUi(@Nullable String status, @Nullable String captureMethod) {
        linkedVerificationStatus = EveAdminModels.normalizeOfficialVerificationStatus(status);
        linkedCaptureMethod = captureMethod != null ? captureMethod.trim() : "";
        linkedOfficialVerified = "verified_official".equals(linkedVerificationStatus);
        updateLinkedCredentialBar();
        if (aiFillBannerContainer != null && aiFillBannerContainer.getVisibility() == View.VISIBLE) {
            String boardLabel = !aiFillBannerBoard.isEmpty() ? aiFillBannerBoard : linkedConductingBoard;
            showAiFillBanner(
                    boardLabel,
                    linkedVerificationStatus,
                    linkedCaptureMethod,
                    aiFillBannerDuplicateName,
                    aiFillBannerOptionEAdvisory);
        }
    }

    private void showAiFillBanner(
            @NonNull String board,
            boolean isVerified,
            @Nullable String duplicateName,
            boolean optionEAdvisory) {
        showAiFillBanner(
                board,
                isVerified ? "verified_official" : linkedVerificationStatus,
                linkedCaptureMethod,
                duplicateName,
                optionEAdvisory);
    }

    private void showAiFillBanner(
            @NonNull String board,
            @Nullable String verificationStatus,
            @Nullable String captureMethod,
            @Nullable String duplicateName,
            boolean optionEAdvisory) {
        aiFillBannerBoard = board;
        aiFillBannerDuplicateName = duplicateName;
        aiFillBannerOptionEAdvisory = optionEAdvisory;
        if (aiFillBannerContainer == null || aiFillBannerTextView == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        String normStatus = EveAdminModels.normalizeOfficialVerificationStatus(verificationStatus);
        String sourceLabel = !board.trim().isEmpty() ? board.trim() : "Online AI";
        String verLabel = EveAdminExamEditorHelper.formatVerificationBadgeLabel(normStatus, captureMethod, stagedMirrorSourceUrl);
        aiFillBannerTextView.setText("Filled from " + sourceLabel + " \u2022 " + verLabel + " \u2014 Review & tap \u2713 to save");
        aiFillBannerTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        int accentKey = "verified_official".equals(normStatus)
                ? Theme.key_windowBackgroundWhiteGreenText
                : ("admin_uploaded".equals(normStatus)
                        ? Theme.key_windowBackgroundWhiteBlueText
                        : Theme.key_color_orange);
        int accentTint = Theme.getColor(accentKey, rp);
        aiFillBannerContainer.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accentTint, 0.14f)));

        if (aiFillBannerExtraView != null) {
            StringBuilder extra = new StringBuilder();
            if (duplicateName != null && !duplicateName.trim().isEmpty()) {
                extra.append("\u26a0 Possible duplicate exam exists: \"").append(duplicateName.trim()).append("\"");
            }
            if (optionEAdvisory) {
                if (extra.length() > 0) extra.append("\n");
                extra.append("\u26a0 Board uses 5th option E (kept OFF by default — enable below if needed)");
            }
            if (extra.length() > 0) {
                aiFillBannerExtraView.setText(extra.toString());
                aiFillBannerExtraView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));
                aiFillBannerExtraView.setVisibility(View.VISIBLE);
            } else {
                aiFillBannerExtraView.setVisibility(View.GONE);
            }
        }
        aiFillBannerContainer.setVisibility(View.VISIBLE);
    }

    private void openExtractFromUrlDialog() {
        Activity act = getParentActivity();
        if (act == null || saving || aiLookupInFlight) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        EditTextBoldCursor urlEt = new EditTextBoldCursor(act);
        urlEt.setHint("https://rpsc.rajasthan.gov.in/...");
        urlEt.setSingleLine(true);
        urlEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        urlEt.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        box.addView(urlEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        new AlertDialog.Builder(act, rp)
                .setTitle("Extract from Official URL")
                .setMessage("Paste an official .gov.in, .nic.in, .ac.in, or board notification URL.")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Extract", (d, w) -> {
                    String u = urlEt.getText() != null ? urlEt.getText().toString().trim() : "";
                    if (!u.toLowerCase(Locale.US).startsWith("https://")) {
                        if (BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin("Paste an official https:// URL.").show();
                        }
                        return;
                    }
                    JSONObject payload = new JSONObject();
                    try {
                        payload.put("mode", "url");
                        payload.put("officialUrl", u);
                    } catch (Exception ignored) {
                        FileLog.e("EveAdminExamEditor: failed to build URL extract payload", ignored);
                    }
                    runAiExamLookup(payload, "Extracting pattern from official URL...");
                })
                .show();
    }

    private void resetSuggestState() {
        inFlightSuggestQuery = "";
        inFlightSuggestOwnerSeq = -1;
        inFlightSuggestSeq = -1;
        lastCompletedSuggestQuery = "";
        lastCompletedSuggestAtMs = 0L;
        lastCompletedSuggestResult = null;
    }

    private void scheduleExamSuggest(@Nullable String rawText) {
        cancelPendingSuggest();
        String plain = EveAnimatedEmojiHelper.stripMarkupToPlainText(
                rawText != null ? rawText : "").replaceAll("\\s+", " ").trim();
        if (plain.length() < SUGGEST_MIN_CHARS) {
            if (plain.isEmpty()) {
                resetSuggestState();
            }
            setSuggestLoading(false);
            hideSuggestionsUi();
            return;
        }
        if (plain.length() > SUGGEST_MAX_CHARS) {
            plain = plain.substring(0, SUGGEST_MAX_CHARS).trim();
        }
        // R1 (EVE-4B Batch 2.0): Never silently drop suggestions forever on active IME composing spans
        // (Gboard/Samsung keep composing spans active on single words like "Jee", "Neet").
        if (suppressSuggestSearch || linkedExamActive) {
            return;
        }
        boolean isComposing = false;
        if (nameInput != null && nameInput.getEditText() != null && nameInput.getEditText().getText() instanceof android.text.Spannable) {
            android.text.Spannable sp = (android.text.Spannable) nameInput.getEditText().getText();
            isComposing = android.view.inputmethod.BaseInputConnection.getComposingSpanStart(sp) != -1;
        }
        final String query = plain;
        final String normQuery = EveExamDiscoveryCoordinator.normalizeQuery(query);
        final int catSeq = suggestRequestSeq;
        final int onlineSeq = onlineSearchRequestSeq;
        final long nowMs = System.currentTimeMillis();
        EveExamDiscoveryCoordinator.SuggestCacheDecision warmDecision =
                EveExamDiscoveryCoordinator.evaluateSuggestCache(
                        query,
                        inFlightSuggestQuery,
                        lastCompletedSuggestQuery,
                        lastCompletedSuggestResult != null,
                        nowMs,
                        lastCompletedSuggestAtMs,
                        EveExamDiscoveryCoordinator.SUGGEST_CACHE_TTL_MS);
        boolean hasWarmCatalog = warmDecision == EveExamDiscoveryCoordinator.SuggestCacheDecision.RETURN_CACHED
                && lastCompletedSuggestResult != null
                && !lastCompletedSuggestResult.suggestions.isEmpty();
        EveExamDiscoveryCoordinator.SuggestScheduleDecision sched =
                EveExamDiscoveryCoordinator.decideSuggestSchedule(
                        query,
                        isComposing,
                        hasWarmCatalog,
                        EveAdminConfig.isAdminAvailable(),
                        SUGGEST_MIN_CHARS);
        lastSuggestDiagnostics = EveExamDiscoveryCoordinator.formatSafeSuggestDiagnostics(
                sched.shouldScheduleIdentity, isComposing,
                hasWarmCatalog && lastCompletedSuggestResult != null ? lastCompletedSuggestResult.suggestions.size() : 0,
                renderedExamCardCount, 0, isComposing ? "compose_scheduled" : "scheduled");
        if (hasWarmCatalog && !onlineSearchHasRenderedResults && !normQuery.equals(lastRenderedOnlineQuery)) {
            setSuggestLoading(false);
            renderExamSuggestions(lastCompletedSuggestResult);
        } else if (sched.shouldScheduleCatalog && !normQuery.equals(lastRenderedOnlineQuery)) {
            // Stage 1: >=2 chars, 400ms idle (450ms bounded compose-settle) -> local catalog (0 external credits).
            pendingSuggestRunnable = () -> {
                pendingSuggestRunnable = null;
                if (destroyed || catSeq != suggestRequestSeq || linkedExamActive) return;
                if (EveAdminConfig.isAdminAvailable()) {
                    executeExamSuggest(query, catSeq);
                } else {
                    renderEmptyCatalogConfirmAction(query, true);
                }
            };
            AndroidUtilities.runOnUIThread(pendingSuggestRunnable, sched.catalogDelayMs);
        }

        // Stage 2 (EVE-4B Batch 2.0 R2): Identity-First Exam Cards via Gemini + Catalog (NOT raw Tavily web URLs!).
        if (sched.shouldScheduleIdentity && !normQuery.equals(lastRenderedOnlineQuery)) {
            pendingOnlineSearchRunnable = () -> {
                pendingOnlineSearchRunnable = null;
                if (destroyed || onlineSeq != onlineSearchRequestSeq || linkedExamActive) return;
                executeIdentitySuggest(query, onlineSeq);
            };
            AndroidUtilities.runOnUIThread(pendingOnlineSearchRunnable, sched.identityDelayMs);
        }
    }

    /**
     * EVE-4B Batch 2.0 (R1/R2): Stage 2 identity resolver returning up to 5 structured Exam Identity Cards.
     * Parses JSON strictly off the main thread inside repo.runWithAdminToken().
     * Never wipes already-rendered valid Exam Cards on empty/429/error responses.
     */
    private void executeIdentitySuggest(@NonNull String query, int seq) {
        final String clean = query.trim();
        final String normQuery = EveExamDiscoveryCoordinator.normalizeQuery(clean);
        if (clean.length() < SUGGEST_MIN_CHARS || destroyed || seq != onlineSearchRequestSeq) return;
        if (!EveAdminConfig.isAdminAvailable()) return;
        setSuggestLoading(true);
        final EveAdminExamEditorHelper.CallbackSnapshot snap = captureCallbackSnapshot(seq);
        final EveAdminRepository.ResultCallback<EveAdminModels.AiExamSuggestResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiExamSuggestResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiExamSuggestResult result) {
                        if (isCallbackSnapshotStale(snap, onlineSearchRequestSeq)) return;
                        setSuggestLoading(false);
                        int cardCount = result != null ? result.suggestions.size() : 0;
                        lastSuggestDiagnostics = EveExamDiscoveryCoordinator.formatSafeSuggestDiagnostics(
                                true, false,
                                lastCompletedSuggestResult != null ? lastCompletedSuggestResult.suggestions.size() : 0,
                                cardCount, result != null ? result.httpStatus : 200,
                                cardCount > 0 ? (result.isFallback ? "fallback_cards" : "identity_ok") : "identity_empty");
                        if (result == null || result.suggestions.isEmpty()) {
                            // Non-destructive: preserve valid catalog cards if already rendered for this query!
                            if (EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(
                                    renderedExamCardCount, lastRenderedCatalogQuery, normQuery)) {
                                showSuggestStatus("Showing local matches \u2014 no additional exam identities found.", false);
                            } else {
                                renderEmptyCatalogConfirmAction(clean, false);
                            }
                            return;
                        }
                        String fallbackErrCode = result != null
                                ? (!result.diagErrorCode.isEmpty() ? result.diagErrorCode : result.aiEnrichmentStatus)
                                : "";
                        String labelText = result != null && result.isFallback
                                ? EveExamDiscoveryCoordinator.classifyHonestErrorWithDiagnostics(
                                        result.httpStatus,
                                        "",
                                        result.diagEndpoint,
                                        fallbackErrCode,
                                        result.diagRequestId,
                                        result.diagConfiguredKeyCount)
                                : "";
                        onlineSearchHasRenderedResults = true;
                        lastRenderedOnlineQuery = normQuery;
                        renderExamSuggestions(result, true);
                        if (!labelText.isEmpty()) {
                            showSuggestStatus(labelText, true);
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (isCallbackSnapshotStale(snap, onlineSearchRequestSeq)) return;
                        setSuggestLoading(false);
                        lastSuggestDiagnostics = EveExamDiscoveryCoordinator.formatSafeSuggestDiagnostics(
                                true, false,
                                lastCompletedSuggestResult != null ? lastCompletedSuggestResult.suggestions.size() : 0,
                                renderedExamCardCount, httpStatus, "identity_err");
                        // Non-destructive: preserve valid Exam Cards on 429/503/network errors!
                        String honest = EveExamDiscoveryCoordinator.classifyHonestErrorWithDiagnostics(
                                httpStatus, message, "/exam-suggest", httpStatus == 503 ? "SERVICE_UNAVAILABLE" : "", "", -1);
                        if (httpStatus != 401 && httpStatus != 403
                                && EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(
                                renderedExamCardCount, lastRenderedCatalogQuery, normQuery)) {
                            showSuggestStatus(honest + " (showing saved matches)", true);
                            return;
                        }
                        if (httpStatus == 401 || httpStatus == 403) {
                            hideSuggestionsUi();
                        }
                        showSuggestStatus(honest, true);
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiExamSuggestResult res = repo.exams.suggestExamsWithAi(token, clean);
            repo.postSuccess(cb, res);
        });
    }

    private void executeExamSuggest(@NonNull String query, int seq) {
        if (destroyed || seq != suggestRequestSeq) return;
        if (!EveAdminConfig.isAdminAvailable()) {
            setSuggestLoading(false);
            showSuggestStatus("Admin session unavailable \u2014 enter details manually.", true);
            return;
        }
        final String normQuery = EveExamDiscoveryCoordinator.normalizeQuery(query);
        if (normQuery.isEmpty()) {
            setSuggestLoading(false);
            return;
        }
        final long nowMs = System.currentTimeMillis();
        EveExamDiscoveryCoordinator.SuggestCacheDecision decision =
                EveExamDiscoveryCoordinator.evaluateSuggestCache(
                        query,
                        inFlightSuggestQuery,
                        lastCompletedSuggestQuery,
                        lastCompletedSuggestResult != null,
                        nowMs,
                        lastCompletedSuggestAtMs,
                        EveExamDiscoveryCoordinator.SUGGEST_CACHE_TTL_MS);
        if (decision == EveExamDiscoveryCoordinator.SuggestCacheDecision.RETURN_CACHED
                && lastCompletedSuggestResult != null) {
            setSuggestLoading(false);
            if (lastCompletedSuggestResult.suggestions.isEmpty()) {
                renderEmptyCatalogConfirmAction(query);
            } else {
                renderExamSuggestions(lastCompletedSuggestResult);
            }
            return;
        }
        if (decision == EveExamDiscoveryCoordinator.SuggestCacheDecision.SKIP_IN_FLIGHT) {
            // R2: Hand off active delivery to this latest matching sequence instead of leaving a dead end.
            inFlightSuggestSeq = seq;
            setSuggestLoading(true);
            return;
        }
        final EveAdminExamEditorHelper.CallbackSnapshot suggestSnap = captureCallbackSnapshot(seq);
        inFlightSuggestQuery = normQuery;
        inFlightSuggestOwnerSeq = seq;
        inFlightSuggestSeq = seq;
        EveAdminRepository.ResultCallback<EveAdminModels.AiExamSuggestResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiExamSuggestResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiExamSuggestResult result) {
                        boolean wasActiveQuery = normQuery.equals(inFlightSuggestQuery) && inFlightSuggestOwnerSeq == seq;
                        int activeSeqForQuery = wasActiveQuery ? inFlightSuggestSeq : seq;
                        if (wasActiveQuery) {
                            inFlightSuggestQuery = "";
                            inFlightSuggestOwnerSeq = -1;
                            inFlightSuggestSeq = -1;
                        }
                        long curGen = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getAccountGeneration(UserConfig.selectedAccount);
                        boolean matchExact = suggestSnap.matches(destroyed, isCurrentAdminSessionAvailable(),
                                resolveCurrentOwnerUid(), UserConfig.selectedAccount, curGen,
                                selectionGeneration, suggestRequestSeq);
                        boolean matchCoalesced = wasActiveQuery
                                && activeSeqForQuery == suggestRequestSeq
                                && suggestSnap.matches(destroyed, isCurrentAdminSessionAvailable(),
                                resolveCurrentOwnerUid(), UserConfig.selectedAccount, curGen,
                                selectionGeneration, seq);
                        if (!matchExact && !matchCoalesced) {
                            return;
                        }
                        if (result == null || !result.isFallback) {
                            lastCompletedSuggestQuery = normQuery;
                            lastCompletedSuggestAtMs = System.currentTimeMillis();
                            lastCompletedSuggestResult = result != null
                                    ? result
                                    : new EveAdminModels.AiExamSuggestResult(query, null, false, "local_catalog", "", false, System.currentTimeMillis());
                            if (result != null && !result.suggestions.isEmpty()) {
                                lastOfflineCatalogResult = result;
                                lastOfflineCatalogOwnerUid = boundOwnerUid;
                                lastOfflineCatalogAccount = boundAccount;
                            }
                        }
                        setSuggestLoading(false);
                        // R1/Batch 1.7 R15: Never blindly auto-stage on empty catalog results, and never overwrite newer online results.
                        if (result == null || result.suggestions.isEmpty()) {
                            if (normQuery.equals(lastRenderedOnlineQuery)) {
                                return;
                            }
                            renderEmptyCatalogConfirmAction(query, false);
                            return;
                        }
                        if (normQuery.equals(lastRenderedOnlineQuery)) {
                            return;
                        }
                        renderExamSuggestions(result);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        boolean wasActiveQuery = normQuery.equals(inFlightSuggestQuery) && inFlightSuggestOwnerSeq == seq;
                        int activeSeqForQuery = wasActiveQuery ? inFlightSuggestSeq : seq;
                        if (wasActiveQuery) {
                            inFlightSuggestQuery = "";
                            inFlightSuggestOwnerSeq = -1;
                            inFlightSuggestSeq = -1;
                        }
                        long curGen = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getAccountGeneration(UserConfig.selectedAccount);
                        boolean matchExact = suggestSnap.matches(destroyed, isCurrentAdminSessionAvailable(),
                                resolveCurrentOwnerUid(), UserConfig.selectedAccount, curGen,
                                selectionGeneration, suggestRequestSeq);
                        boolean matchCoalesced = wasActiveQuery
                                && activeSeqForQuery == suggestRequestSeq
                                && suggestSnap.matches(destroyed, isCurrentAdminSessionAvailable(),
                                resolveCurrentOwnerUid(), UserConfig.selectedAccount, curGen,
                                selectionGeneration, seq);
                        if (!matchExact && !matchCoalesced) {
                            return;
                        }
                        setSuggestLoading(false);
                        // R1: Strictly separate 401/403 auth denial from empty catalog results.
                        // Never fall back to stale cached results or show empty-catalog confirmation on denial.
                        if (httpStatus == 401 || httpStatus == 403) {
                            if (suggestionsContainer != null) {
                                suggestionsContainer.removeAllViews();
                                suggestionsContainer.setVisibility(View.GONE);
                            }
                            showSuggestStatus(EveExamDiscoveryCoordinator.classifyHonestError(httpStatus, message), true);
                            return;
                        }
                        String normQuery = EveExamDiscoveryCoordinator.normalizeQuery(query);
                        if (EveExamDiscoveryCoordinator.shouldKeepOfflineCatalogFallback(httpStatus)
                                && lastOfflineCatalogResult != null
                                && !lastOfflineCatalogResult.suggestions.isEmpty()
                                && EveExamDiscoveryCoordinator.normalizeQuery(lastOfflineCatalogResult.query).equals(normQuery)
                                && boundOwnerUid.equals(lastOfflineCatalogOwnerUid)
                                && boundAccount == lastOfflineCatalogAccount) {
                            renderExamSuggestions(lastOfflineCatalogResult);
                            showSuggestStatus("Offline cached results \u2014 " + EveExamDiscoveryCoordinator.classifyHonestError(httpStatus, message), true);
                            return;
                        }
                        renderEmptyCatalogConfirmAction(query);
                        showSuggestStatus(EveExamDiscoveryCoordinator.classifyHonestError(httpStatus, message), true);
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            JSONObject root = repo.exams.searchOfficialExamCatalogLocal(token, query, 12);
            EveAdminModels.CatalogSearchResult parsedCatalog = EveAdminModels.CatalogSearchResult.fromJson(query, root);
            EveAdminModels.AiExamSuggestResult res = parsedCatalog.toSuggestResult();
            repo.postSuccess(cb, res);
        });
    }

    private void renderExamSuggestions(@NonNull EveAdminModels.AiExamSuggestResult result) {
        renderExamSuggestions(result, false);
    }

    private void renderExamSuggestions(@NonNull EveAdminModels.AiExamSuggestResult result, boolean isIdentityStage) {
        // R2: Never let a slower Stage 1 catalog response overwrite newer Stage 2 identity cards!
        if (suggestionsContainer == null || destroyed || (!isIdentityStage && onlineSearchHasRenderedResults)) return;
        Context context = suggestionsContainer.getContext();
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int whiteBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);

        suggestionsContainer.removeAllViews();
        List<EveAdminModels.AiExamSuggestionItem> filteredSuggestions = new ArrayList<>();
        for (EveAdminModels.AiExamSuggestionItem candidate : result.suggestions) {
            if (candidate == null) continue;
            if (EveAdminExamEditorHelper.isRawWebLeadForDropdown(
                    "", candidate.officialName, candidate.officialWebsiteUrl)) {
                continue;
            }
            filteredSuggestions.add(candidate);
            if (filteredSuggestions.size() >= EveAdminModels.AiExamSuggestResult.MAX_IDENTITY_CARDS) {
                break;
            }
        }
        int count = filteredSuggestions.size();
        renderedExamCardCount = count;
        lastRenderedCatalogQuery = EveExamDiscoveryCoordinator.normalizeQuery(result.query);
        for (int i = 0; i < count; i++) {
            final EveAdminModels.AiExamSuggestionItem item = filteredSuggestions.get(i);
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(Theme.createRoundRectDrawable(dp(9), whiteBg));
            row.setClickable(true);
            row.setFocusable(true);
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                row.setForeground(Theme.getSelectorDrawable(false));
            }

            LinearLayout titleRow = new LinearLayout(context);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleTv = new TextView(context);
            titleTv.setText(item.officialName);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(black);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleRow.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            if (item.isBundle) {
                TextView badge = new TextView(context);
                badge.setText("Bundle");
                badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
                badge.setTypeface(AndroidUtilities.bold());
                badge.setTextColor(accent);
                badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                badge.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(accent, 0.14f)));
                titleRow.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));
            } else {
                String cardBadgeStatus = item.isVerified
                        ? "verified_official"
                        : (item.isIdentityVerified()
                                ? "verified_official"
                                : (item.isIdentityIssuerBacked() ? "issuer_backed" : "unverified"));
                EveAdminExamEditorHelper.VerificationBadgeVisual badgeVis =
                        EveAdminExamEditorHelper.resolveVerificationBadgeVisual(cardBadgeStatus, "", "");
                titleRow.addView(buildVerificationCheckPill(context, badgeVis, rp),
                        LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));
            }
            row.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            String sub = item.formatCompactSubtitle();
            if (!sub.isEmpty()) {
                TextView subTv = new TextView(context);
                subTv.setText(sub);
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                subTv.setTextColor(gray);
                subTv.setMaxLines(2);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            }

            if (item.advisoryFifthOptionSuggested) {
                TextView advTv = new TextView(context);
                advTv.setText("Uses 5th option E (kept OFF by default)");
                advTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
                advTv.setTextColor(orange);
                row.addView(advTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            }

            row.setOnClickListener(v -> applyExamSuggestion(item));
            suggestionsContainer.addView(row, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, i == count - 1 ? 0 : 6));
        }

        suggestionsContainer.addView(buildExplicitOfficialSearchRow(context, result.query, rp));
        String label = count == 0 && !result.isFallback
                ? "No official issuer matches found \u2014 web/coaching rows filtered."
                : (result.isFallback
                        ? EveExamDiscoveryCoordinator.honestFallbackBannerStatus(
                                count, result.httpStatus, result.aiEnrichmentStatus, result.retryAfterMs)
                        : ("local_catalog".equals(result.modelUsed)
                                ? (count + (count == 1 ? " catalog match" : " catalog matches")
                                        + " \u00b7 Tap to discover syllabus")
                                : (count + (count == 1 ? " official suggestion" : " official suggestions")
                                        + (result.cached ? " (cached)" : "")
                                        + " \u00b7 Tap to auto-fill")));
        showSuggestStatus(label, count == 0 && !result.isFallback);
        suggestionsContainer.setBackground(Theme.createRoundRectDrawable(
                dp(12), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        suggestionsContainer.setVisibility(View.VISIBLE);
    }

    /**
     * EVE-4B R1/R6: Explicit "Search Official Sources" row (triggers POST /api/admin/ai/official-search).
     * Zero Tavily/Gemini calls are ever fired while typing / debouncing.
     */
    private View buildExplicitOfficialSearchRow(@NonNull Context context, @Nullable String rawQuery, @Nullable Theme.ResourcesProvider rp) {
        final String cleanName = rawQuery != null ? rawQuery.trim() : "";
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int whiteBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(9), dp(12), dp(9));
        row.setBackground(Theme.createRoundRectDrawable(dp(9), whiteBg));
        row.setClickable(true);
        row.setFocusable(true);
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            row.setForeground(Theme.getSelectorDrawable(false));
        }
        TextView titleTv = new TextView(context);
        titleTv.setText("Search Official Sources");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(accent);
        row.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextView subTv = new TextView(context);
        subTv.setText("Explicitly search official portals & PDFs (0 calls while typing)");
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        subTv.setTextColor(gray);
        row.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
        row.setOnClickListener(v -> {
            String target = !cleanName.isEmpty() ? cleanName : currentTargetExamName();
            if (target.length() >= SUGGEST_MIN_CHARS) {
                executeExplicitOfficialSearch(target);
            }
        });
        row.setLayoutParams(LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        return row;
    }

    private void executeExplicitOfficialSearch(@NonNull String query) {
        executeExplicitOfficialSearch(query, false);
    }

    private void executeExplicitOfficialSearch(@NonNull String query, boolean forceRefresh) {
        final String clean = query.trim();
        if (clean.length() < SUGGEST_MIN_CHARS || destroyed) return;
        if (pendingOnlineSearchRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(pendingOnlineSearchRunnable);
            pendingOnlineSearchRunnable = null;
        }
        onlineSearchRequestSeq++;
        final int oSeq = onlineSearchRequestSeq;
        setSuggestLoading(true);
        stagedActionableState = EveExamDiscoveryCoordinator.STATE_SEARCHING_OFFICIAL;
        showSuggestStatus("Searching official & global exam sources\u2026", false);
        final EveAdminModels.SyllabusIdentityRequest idReq = buildCurrentIdentityRequest();
        final EveAdminExamEditorHelper.CallbackSnapshot snap = captureCallbackSnapshot(oSeq);
        final EveAdminRepository.ResultCallback<ParsedOfficialSearchDto> cb = new EveAdminRepository.ResultCallback<ParsedOfficialSearchDto>() {
            @Override
            public void onSuccess(ParsedOfficialSearchDto parsed) {
                if (isCallbackSnapshotStale(snap, onlineSearchRequestSeq)) return;
                setSuggestLoading(false);
                if (parsed == null) {
                    if (!EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(
                            renderedExamCardCount, lastRenderedCatalogQuery, EveExamDiscoveryCoordinator.normalizeQuery(clean))) {
                        stagedActionableState = EveExamDiscoveryCoordinator.STATE_OFFICIAL_SOURCE_UNAVAILABLE;
                        renderInlineSearchStatusWithRetry(clean, "Search returned an empty response.", true);
                    } else {
                        showSuggestStatus("Search returned an empty response \u2014 keeping existing exam matches.", true);
                    }
                    return;
                }
                stagedActionableState = parsed.actionableState;
                if (parsed.leadObjects.isEmpty()) {
                    // Non-destructive: never wipe valid Exam Cards on empty official-search results!
                    boolean showRetry = ("provider_unavailable".equals(parsed.searchStatus) || "no_results".equals(parsed.searchStatus)) && parsed.retryable;
                    String honestText = !parsed.message.isEmpty()
                            ? parsed.message
                            : EveExamDiscoveryCoordinator.describeActionableState(parsed.actionableState, "");
                    if (EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(
                            renderedExamCardCount, lastRenderedCatalogQuery, EveExamDiscoveryCoordinator.normalizeQuery(clean))) {
                        showSuggestStatus(honestText, true);
                    } else {
                        renderInlineSearchStatusWithRetry(clean, honestText, showRetry);
                    }
                    return;
                }
                // EVE-4B Batch 2.2 (R4/R6): NEVER open raw-lead "Official sources" AlertDialog popups.
                // Render official/issuer-backed leads as native Telegram-style inline identity cards directly under Exam Name.
                onlineSearchHasRenderedResults = true;
                renderOfficialIssuerInlineCards(clean, parsed.leadObjects, snap, oSeq);
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (isCallbackSnapshotStale(snap, onlineSearchRequestSeq)) return;
                setSuggestLoading(false);
                String actionState = EveExamDiscoveryCoordinator.mapActionableState(httpStatus, "", "", "", "", "");
                stagedActionableState = actionState;
                String honest = EveExamDiscoveryCoordinator.describeActionableState(actionState, message);
                boolean canRetry = httpStatus != 401 && httpStatus != 403 && httpStatus != 429 && httpStatus != 432;
                if (httpStatus != 401 && httpStatus != 403
                        && EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(
                        renderedExamCardCount, lastRenderedCatalogQuery, EveExamDiscoveryCoordinator.normalizeQuery(clean))) {
                    showSuggestStatus(honest + " (keeping existing exam matches)", true);
                    return;
                }
                renderInlineSearchStatusWithRetry(clean, honest, canRetry);
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject root = repo.exams.searchOfficialSources(token, clean, linkedConductingBoard, idReq, forceRefresh);
            ParsedOfficialSearchDto dto = ParsedOfficialSearchDto.fromRoot(root);
            repo.postSuccess(cb, dto);
        });
    }

    /** Background-parsed immutable DTO for official document search responses (zero main-thread JSON parsing). */
    private static final class ParsedOfficialSearchDto {
        final String searchStatus;
        final String message;
        final String actionableState;
        final boolean cached;
        final boolean retryable;
        final List<JSONObject> leadObjects;

        private ParsedOfficialSearchDto(
                String searchStatus, String message, String actionableState,
                boolean cached, boolean retryable, List<JSONObject> leadObjects) {
            this.searchStatus = searchStatus;
            this.message = message;
            this.actionableState = actionableState;
            this.cached = cached;
            this.retryable = retryable;
            this.leadObjects = leadObjects;
        }

        @Nullable
        static ParsedOfficialSearchDto fromRoot(@Nullable JSONObject root) {
            JSONObject data = root != null ? root.optJSONObject("data") : null;
            if (data == null) return null;
            String searchStatus = data.optString("status", "").trim().toLowerCase(Locale.US);
            String msg = data.optString("message", "").trim();
            String actionState = EveExamDiscoveryCoordinator.mapActionableState(
                    200, data.optString("actionableState", ""), "", searchStatus, "", "");
            JSONArray leads = data.optJSONArray("leads");
            List<JSONObject> list = new ArrayList<>();
            if (leads != null) {
                for (int i = 0; i < leads.length(); i++) {
                    JSONObject item = leads.optJSONObject(i);
                    if (item != null && !item.optString("url", "").trim().isEmpty()) {
                        list.add(item);
                    }
                }
            }
            return new ParsedOfficialSearchDto(
                    searchStatus, msg, actionState,
                    data.optBoolean("cached", false),
                    data.optBoolean("retryable", true),
                    list);
        }
    }

    private void renderInlineSearchStatusWithRetry(@NonNull String query, @NonNull String message, boolean showRetry) {
        showSuggestStatus(message, true);
        if (suggestionsContainer == null || destroyed) return;
        suggestionsContainer.removeAllViews();
        if (showRetry) {
            Context context = suggestionsContainer.getContext();
            Theme.ResourcesProvider rp = getResourceProvider();
            LinearLayout retryRow = new LinearLayout(context);
            retryRow.setOrientation(LinearLayout.VERTICAL);
            retryRow.setPadding(dp(12), dp(9), dp(12), dp(9));
            retryRow.setBackground(Theme.createRoundRectDrawable(dp(9), Theme.getColor(Theme.key_windowBackgroundWhite, rp)));
            retryRow.setClickable(true);
            retryRow.setFocusable(true);
            if (android.os.Build.VERSION.SDK_INT >= 23) retryRow.setForeground(Theme.getSelectorDrawable(false));
            TextView tv = new TextView(context);
            tv.setText("Retry Search");
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setTextColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
            retryRow.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            retryRow.setOnClickListener(v -> executeExplicitOfficialSearch(query, true));
            suggestionsContainer.addView(retryRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            suggestionsContainer.setVisibility(View.VISIBLE);
        } else {
            suggestionsContainer.setVisibility(View.GONE);
        }
    }

    /**
     * EVE-4B Batch 2.2 (R4/R6/R8): Render verified/issuer-backed official leads as native
     * Telegram-style inline cards directly under Exam Name (replacing the old "Official sources"
     * AlertDialog popup and stripping all raw [Web Page] coaching / [Unverified PDF] rows).
     */
    private void renderOfficialIssuerInlineCards(
            @NonNull String cleanQuery,
            @NonNull List<JSONObject> leadObjects,
            @NonNull EveAdminExamEditorHelper.CallbackSnapshot snap,
            int expectedSeq) {
        if (destroyed || suggestionsContainer == null || leadObjects.isEmpty()) return;
        lastRenderedOnlineQuery = EveExamDiscoveryCoordinator.normalizeQuery(cleanQuery);
        Context context = suggestionsContainer.getContext();
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int whiteBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);

        List<JSONObject> officialOnly = new ArrayList<>();
        java.util.Set<String> seenKeys = new java.util.HashSet<>();
        for (JSONObject candidate : leadObjects) {
            if (candidate == null) continue;
            String url = candidate.optString("url", "").trim();
            if (url.isEmpty()) continue;
            boolean allowlisted = candidate.optBoolean("isOfficialAllowlisted", false);
            String title = candidate.optString("title", "").trim();
            String badge = candidate.optString("badgeLabel", "");
            if (!allowlisted || EveAdminExamEditorHelper.isRawWebLeadForDropdown(badge, title, url)) {
                continue;
            }
            String host = candidate.optString("host", "").trim();
            String normKey = (host + "|" + title).toLowerCase(Locale.US);
            if (!seenKeys.add(normKey)) continue;
            officialOnly.add(candidate);
            if (officialOnly.size() >= EveAdminModels.AiExamSuggestResult.MAX_IDENTITY_CARDS) break;
        }
        suggestionsContainer.removeAllViews();
        if (officialOnly.isEmpty()) {
            showSuggestStatus("No official issuer sources found \u2014 coaching/web pages filtered.", true);
            suggestionsContainer.addView(buildExplicitOfficialSearchRow(context, cleanQuery, rp));
            suggestionsContainer.setVisibility(View.VISIBLE);
            return;
        }
        renderedExamCardCount = officialOnly.size();
        for (int i = 0; i < officialOnly.size(); i++) {
            final JSONObject candidate = officialOnly.get(i);
            final String title = candidate.optString("title", "").trim();
            final String url = candidate.optString("url", "").trim();
            final String host = candidate.optString("host", "").trim();
            final String categoryHint = candidate.optString("inferredCategory", "").trim();
            final String boardHint = candidate.optString("boardName", "").trim();
            final int cycleYear = candidate.optInt("cycleYear", 0);
            final boolean isPdf = candidate.optBoolean("isPdf", false) || url.toLowerCase(Locale.US).contains(".pdf");

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(Theme.createRoundRectDrawable(dp(9), whiteBg));
            row.setClickable(true);
            row.setFocusable(true);
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                row.setForeground(Theme.getSelectorDrawable(false));
            }

            LinearLayout titleRow = new LinearLayout(context);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView titleTv = new TextView(context);
            titleTv.setText(!title.isEmpty() ? title : host);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(black);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleRow.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            titleRow.addView(buildVerificationCheckPill(context, EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE, rp),
                    LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));
            row.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            StringBuilder subSb = new StringBuilder();
            if (!boardHint.isEmpty()) subSb.append(boardHint);
            else if (!host.isEmpty()) subSb.append(host);
            if (cycleYear >= 1990) {
                if (subSb.length() > 0) subSb.append(" \u2022 ");
                subSb.append(cycleYear);
            }
            if (!categoryHint.isEmpty()) {
                if (subSb.length() > 0) subSb.append(" \u2022 ");
                subSb.append(categoryHint);
            }
            if (subSb.length() > 0) {
                TextView subTv = new TextView(context);
                subTv.setText(subSb.toString());
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                subTv.setTextColor(gray);
                subTv.setMaxLines(1);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            }

            row.setOnClickListener(v -> {
                if (isCallbackSnapshotStale(snap, onlineSearchRequestSeq) || expectedSeq != onlineSearchRequestSeq) return;
                String selCat = !categoryHint.isEmpty()
                        ? categoryHint
                        : EveExamDiscoveryCoordinator.inferCategoryFromIdentity(title);
                if (!isFieldManual("category") && !selCat.isEmpty()) {
                    suppressDraftSave = true;
                    try {
                        if (categoryInput != null) categoryInput.setText(selCat);
                        else initialCategory = selCat;
                        markFieldOwner("category", "auto");
                    } finally {
                        suppressDraftSave = false;
                    }
                }
                selectedOfficialYear = cycleYear >= 1990 ? cycleYear : 0;
                linkedConductingBoard = !boardHint.isEmpty() ? boardHint : linkedConductingBoard;
                String typedIdentity = !cleanQuery.isEmpty() ? cleanQuery : currentTargetExamName();
                linkedOfficialName = !typedIdentity.isEmpty() ? typedIdentity : title;
                expandSyllabus = true;
                hideSuggestionsUi();
                updateList();
                if (!isPdf && !EveExamDiscoveryCoordinator.shouldOpenInOfficialPortalWebView(url)) {
                    Activity act = getParentActivity();
                    if (act != null && url.startsWith("https://")) {
                        Browser.openUrl(act, url);
                    }
                    return;
                }
                stagedActionableState = EveExamDiscoveryCoordinator.STATE_FETCHING_DOCUMENT;
                showSuggestStatus(EveExamDiscoveryCoordinator.describeActionableState(stagedActionableState, ""), false);
                List<String> singleLead = Collections.singletonList(url);
                startStageOfficialSyllabusPdf(
                        isPdf ? url : "",
                        isPdf ? "" : url,
                        !title.isEmpty() ? title : linkedOfficialName,
                        singleLead,
                        linkedOfficialName,
                        null);
            });
            suggestionsContainer.addView(row, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, i == officialOnly.size() - 1 ? 0 : 6));
        }
        suggestionsContainer.addView(buildExplicitOfficialSearchRow(context, cleanQuery, rp));
        suggestionsContainer.setBackground(Theme.createRoundRectDrawable(
                dp(12), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        suggestionsContainer.setVisibility(View.VISIBLE);
        showSuggestStatus(officialOnly.size() + " official issuer match(es) \u2014 tap to verify syllabus", false);
    }

    /**
     * EVE-4B Batch 2.2 (R8): Crisp native Telegram checkmark pill badge
     * (Green = Verified Official, Blue = Official/Issuer-Backed, Red = Unverified).
     */
    private View buildVerificationCheckPill(
            @NonNull Context context,
            @NonNull EveAdminExamEditorHelper.VerificationBadgeVisual visual,
            @Nullable Theme.ResourcesProvider rp) {
        int colorKey = visual == EveAdminExamEditorHelper.VerificationBadgeVisual.VERIFIED_GREEN
                ? Theme.key_windowBackgroundWhiteGreenText
                : (visual == EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE
                        ? Theme.key_windowBackgroundWhiteBlueText
                        : Theme.key_text_RedBold);
        int tint = Theme.getColor(colorKey, rp);
        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(5), dp(2), dp(6), dp(2));
        pill.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(tint, 0.14f)));

        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.msg_select);
        icon.setColorFilter(tint);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pill.addView(icon, LayoutHelper.createLinear(12, 12, 0, 0, 3, 0));

        TextView label = new TextView(context);
        label.setText(EveAdminExamEditorHelper.resolveVerificationVisualLabel(visual));
        label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        label.setTypeface(AndroidUtilities.bold());
        label.setTextColor(tint);
        pill.addView(label, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        return pill;
    }

    /**
     * EVE-P3-4A R1: Eliminate the empty-catalog dead end. Even when data.matches and
     * data.authorities are both empty (fresh, cached-empty, or offline), confirming the
     * typed name immediately launches official discovery with zero URL/PDF/AI command.
     */
    private void renderEmptyCatalogConfirmAction(@NonNull String rawTypedQuery) {
        renderEmptyCatalogConfirmAction(rawTypedQuery, false);
    }

    private void renderEmptyCatalogConfirmAction(@NonNull String rawTypedQuery, boolean searchCatalogFirst) {
        if (suggestionsContainer == null || destroyed) return;
        final String cleanName = rawTypedQuery.trim();
        if (!lastRenderedOnlineQuery.isEmpty()
                && lastRenderedOnlineQuery.equals(EveExamDiscoveryCoordinator.normalizeQuery(cleanName))) {
            return;
        }
        if (cleanName.length() < SUGGEST_MIN_CHARS) {
            suggestionsContainer.removeAllViews();
            suggestionsContainer.setVisibility(View.GONE);
            return;
        }
        Context context = suggestionsContainer.getContext();
        Theme.ResourcesProvider rp = getResourceProvider();
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int whiteBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        suggestionsContainer.removeAllViews();
        renderedExamCardCount = 0;
        lastRenderedCatalogQuery = "";
        // R1: EXACTLY ONE clean "Search Official Sources" action (no duplicate buttons!).
        suggestionsContainer.addView(buildExplicitOfficialSearchRow(context, cleanName, rp));
        suggestionsContainer.setBackground(Theme.createRoundRectDrawable(
                dp(12), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        suggestionsContainer.setVisibility(View.VISIBLE);
        showSuggestStatus(searchCatalogFirst
                ? "Tap below to search official sources."
                : "No local catalog match \u2014 tap Search Official Sources.", false);
    }

    public void applyExamSuggestion(@NonNull EveAdminModels.AiExamSuggestionItem item) {
        cancelPendingSuggest();
        hideSuggestionsUi();

        // A directory/catalog lead is not a resolved PDF verification, but tapping the card
        // intentionally fills canonical Official Exam Name, Conducting Board, and Category
        // (preserving any independently edited non-identity fields).
        if (item.isCatalogLead()) {
            suppressSuggestSearch = true;
            suppressDraftSave = true;
            try {
                if (nameInput != null && !item.officialName.isEmpty()
                        && EveAdminExamEditorHelper.shouldApplyIntentionalCardField(fieldOwners, "name", true)) {
                    String shortName = EveAdminExamEditorHelper.suggestShortDisplayName(item.officialName);
                    lastAutoFilledName = shortName;
                    nameInput.setText(shortName);
                    markFieldOwner("name", "auto");
                    EditTextBoldCursor et = nameInput.getEditText();
                    if (et != null) et.setSelection(et.length());
                }
                if (EveAdminExamEditorHelper.shouldApplyIntentionalCardField(fieldOwners, "category", false)) {
                    String inferredCat = !item.category.isEmpty() && !"General".equalsIgnoreCase(item.category)
                            ? item.category
                            : EveExamDiscoveryCoordinator.inferCategoryFromIdentity(item.officialName + " " + item.conductingBoard);
                    if (!inferredCat.isEmpty()) {
                        if (categoryInput != null) categoryInput.setText(inferredCat);
                        else initialCategory = inferredCat;
                        markFieldOwner("category", "auto");
                    }
                }
            } finally {
                suppressDraftSave = false;
                suppressSuggestSearch = false;
            }
            if (stagedSyllabusUrl.isEmpty() && initialSyllabusUrl.isEmpty()) {
                clearAutoOwnedFieldsOnScopeChange();
            }
            if (!item.officialName.equalsIgnoreCase(linkedOfficialName)
                    || !item.conductingBoard.equalsIgnoreCase(linkedConductingBoard)) {
                selectionGeneration++;
                selectedDepartment = ""; selectedPost = ""; selectedLevel = "";
                selectedStage = ""; selectedPaper = ""; selectedPaperRole = "";
                selectedSubject = ""; selectedSectionLabel = ""; selectedOfficialYear = 0;
            }
            if (item.officialYear >= 1990) {
                selectedOfficialYear = item.officialYear;
            }
            linkedConductingBoard = item.conductingBoard;
            linkedOfficialName = item.officialName;
            linkedOfficialVerified = false;
            linkedVerificationStatus = "unverified";
            linkedExamActive = false;
            expandSyllabus = true;
            updateLinkedCredentialBar();
            updateList();
            // EVE-4B Batch 2.1 (R3): Enforce requiresScopeSelection() — never start staging on an ambiguous family!
            if (item.requiresScopeSelection()) {
                final List<String> variants = item.getPaperVariants();
                if (variants != null && variants.size() > 1 && !destroyed) {
                    final int scopeSeq = stagedPdfSeq;
                    final EveAdminExamEditorHelper.CallbackSnapshot scopeSnap = captureCallbackSnapshot(scopeSeq);
                    stagedSyllabusStatusNote = "Select paper or post scope before verifying official syllabus.";
                    updateStagedPdfBarUi();
                    showRecycledChoicePickerDialog("Select paper / scope", "Search scope…",
                            variants, "", selectedScope -> {
                                if (isCallbackSnapshotStale(scopeSnap, stagedPdfSeq)) return;
                                selectionGeneration++;
                                selectedPaper = selectedScope;
                                String scopedName = item.officialName + " — " + selectedScope;
                                linkedOfficialName = scopedName;
                                updateLinkedCredentialBar();
                                startStageOfficialSyllabusPdf("", item.officialWebsiteUrl, scopedName,
                                        item.sourceUrls, scopedName, null);
                            });
                } else {
                    stagedDiscoveryStatus = "paper_selection_required";
                    stagedSyllabusStatusNote = "Select a specific post, grade, or paper before verifying the official syllabus.";
                    updateStagedPdfBarUi();
                    showSuggestStatus("Select a specific post or paper scope first.", false);
                }
                return;
            }
            startStageOfficialSyllabusPdf("", item.officialWebsiteUrl, item.officialName,
                    item.sourceUrls, item.officialName, null);
            return;
        }

        // Pack 10A: Instant auto-swap — immediately discard previous staged PDF before starting new lookup/staging
        discardStagedSyllabusPdf(false);

        suppressSuggestSearch = true;
        suppressDraftSave = true;
        suppressTimeSync = true;
        try {
            if (!item.officialName.isEmpty()) {
                linkedExamActive = true;
                linkedOfficialName = item.officialName;
                linkedConductingBoard = item.conductingBoard;
                // R3: Suggestion metadata or URL allowlist alone NEVER mints authoritative verified_official badge.
                linkedVerificationStatus = "unverified";
                linkedOfficialVerified = false;
            }
            if (nameInput != null && !item.officialName.isEmpty()
                    && EveAdminExamEditorHelper.shouldApplyIntentionalCardField(fieldOwners, "name", true)) {
                String shortName = EveAdminExamEditorHelper.suggestShortDisplayName(item.officialName);
                lastAutoFilledName = shortName;
                nameInput.setText(shortName);
                markFieldOwner("name", "auto");
                EditTextBoldCursor et = nameInput.getEditText();
                if (et != null) et.setSelection(et.length());
            }
            if (EveAdminExamEditorHelper.shouldApplyIntentionalCardField(fieldOwners, "category", false)
                    && !item.category.isEmpty() && !"General".equalsIgnoreCase(item.category)) {
                if (categoryInput != null) {
                    categoryInput.setText(item.category);
                } else {
                    initialCategory = item.category;
                }
                markFieldOwner("category", "auto");
            }
            if (!isFieldProtectedFromAi("minutes") && item.timeLimitMinutes > 0) {
                baseTimeLimitMinutes = item.timeLimitMinutes;
                if (minutesInput != null) {
                    minutesInput.setText(String.valueOf(baseTimeLimitMinutes));
                }
                markFieldOwner("minutes", "auto");
            }
            // Pack 10A: Never leave stale 25/25 defaults when suggestion lacks totals (e.g. multi-paper bundles)
            if (!isFieldProtectedFromAi("count") && countInput != null) {
                countInput.setText(item.questionCount > 0 ? String.valueOf(item.questionCount) : "");
                markFieldOwner("count", item.questionCount > 0 ? "auto" : "none");
            }
            if (!isFieldProtectedFromAi("totalMarks") && totalMarksInput != null) {
                totalMarksInput.setText(item.totalMarks > 0.0
                        ? EveAdminModels.MarkingRules.formatCompactNumber(item.totalMarks)
                        : "");
                markFieldOwner("totalMarks", item.totalMarks > 0.0 ? "auto" : "none");
            }
            if (!isFieldProtectedFromAi("neg")) {
                if (!EveAdminExamEditorHelper.isUnresolvedPenalty(item.negativeMarkFraction)) {
                    negativeMarkUnresolved = false;
                    if (isPresetValue(NEG_PRESETS, item.negativeMarkFraction)) {
                        customNegVisible = false;
                        selectedNeg = item.negativeMarkFraction;
                        if (customNegInput != null) customNegInput.setText("");
                        if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                    } else {
                        customNegVisible = true;
                        selectedNeg = item.negativeMarkFraction;
                        if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
                        if (customNegInput != null) customNegInput.setText(item.negativeMarkFraction);
                    }
                    markFieldOwner("neg", "auto");
                } else {
                    negativeMarkUnresolved = true;
                    customNegVisible = false;
                    selectedNeg = "";
                    if (customNegInput != null) customNegInput.setText("");
                    if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                    markFieldOwner("neg", "none");
                }
            }

            // Strictly enforce Option B: omrFifthOptionEnabled ALWAYS starts false (advisory only)
            omrFifthOptionEnabled = false;
            if (item.advisoryFifthOptionSuggested && omrExtraMinutesValue <= 0) {
                omrExtraMinutesValue = 10;
            }
            if (omrToggleCell != null) omrToggleCell.setChecked(false);
            if (omrContainer != null) omrContainer.setVisibility(View.GONE);

            // R31: Keep officialWebsiteUrl strictly as a discovery seed — NEVER write a homepage into syllabusUrlInput.
            if (!isFieldProtectedFromAi("syllabusUrl") && syllabusUrlInput != null) {
                syllabusUrlInput.setText("");
                markFieldOwner("syllabusUrl", "none");
            }
            if (!item.officialWebsiteUrl.isEmpty()) {
                expandSyllabus = true;
            }

            // Zero cutoffs by design
            cutoffMode = "off";
            expandCutoffs = false;
            expandOfficialCutoffs = false;
            if (!isFieldProtectedFromAi("officialYear")) {
                initialOfficialYear = "";
                if (officialYearInput != null) officialYearInput.setText("");
                markFieldOwner("officialYear", "none");
            }
            applyCutoffsToInputs(Collections.emptyMap(), manualCutoffInputs, true);
            applyCutoffsToInputs(Collections.emptyMap(), officialCutoffInputs, true);
        } finally {
            suppressTimeSync = false;
            suppressDraftSave = false;
            suppressSuggestSearch = false;
        }

        Theme.ResourcesProvider rp = getResourceProvider();
        updateLinkedCredentialBar();
        updateOmrTimeBreakdownUi();
        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
        clearCutoffErrors();
        syncDoneButtonState();
        refreshAvatarPreview();
        refreshCutoffSanityHint();
        refreshLiveSummary();
        updateList();
        persistDraftSafely();

        if (BulletinFactory.canShowBulletin(this)) {
            String msg = "Checking official syllabus for " + item.officialName;
            if (item.advisoryFifthOptionSuggested) {
                msg += " (Option E kept OFF)";
            }
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, msg).show();
        }

        // A search lead has no verified fill to announce.
        if (item.questionCount > 0 || item.timeLimitMinutes > 0) {
            showAiFillBanner(item.conductingBoard, false, null, item.advisoryFifthOptionSuggested);
        }
        // R34/R5: For unambiguous non-bundle exams, overlap independent official PDF discovery alongside
        // AI credential enrichment across create, edit, and sub-exam flows (never on reopen automatically).
        if (EveExamDiscoveryCoordinator.shouldStartParallelDiscoveryOnSuggestion(
                item.officialName,
                item.isBundle,
                stagingSyllabusBusy || !stagedSyllabusUrl.isEmpty())) {
            List<String> seedUrls = new ArrayList<>();
            if (!item.officialWebsiteUrl.isEmpty()) {
                seedUrls.add(item.officialWebsiteUrl);
            }
            startStageOfficialSyllabusPdf(
                    "",
                    item.officialWebsiteUrl,
                    item.officialName,
                    seedUrls,
                    item.officialName,
                    null);
            // The official document is the authoritative source. Do not launch a
            // second enrichment request that competes for the verifier and can
            // invalidate its paper-selection callback.
            if (stagingSyllabusBusy || !stagedSyllabusUrl.isEmpty()) return;
        }
        runAiExamLookupDirect(item);
    }

    private void runAiExamLookupDirect(@NonNull EveAdminModels.AiExamSuggestionItem suggestion) {
        if (destroyed || suggestion.officialName.isEmpty()) return;
        String lookupQuery = (suggestion.officialName + " " + suggestion.conductingBoard).trim();
        JSONObject payload = new JSONObject();
        try {
            payload.put("mode", "search");
            payload.put("query", lookupQuery);
            String bName = !suggestion.conductingBoard.isEmpty() ? suggestion.conductingBoard : linkedConductingBoard;
            if (!bName.isEmpty()) payload.put("boardName", bName);
            if (!selectedDepartment.isEmpty()) payload.put("department", selectedDepartment);
            if (!selectedPost.isEmpty()) payload.put("post", selectedPost);
            if (!selectedStage.isEmpty()) payload.put("stage", selectedStage);
            if (!selectedLevel.isEmpty()) payload.put("level", selectedLevel);
            if (!selectedPaper.isEmpty()) payload.put("paper", selectedPaper);
            if (!selectedPaperRole.isEmpty()) payload.put("paperRole", selectedPaperRole);
            if (!selectedSubject.isEmpty()) payload.put("subject", selectedSubject);
            int yr = suggestion.officialYear >= 1990 ? suggestion.officialYear : selectedOfficialYear;
            if (yr >= 1990) payload.put("officialYear", yr);
        } catch (Exception ignored) {
            return;
        }
        final int seq = ++lookupSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot snap = captureCallbackSnapshot(seq);
        aiLookupInFlight = true;
        setSuggestLoading(true);
        showSuggestStatus("Fetching official exam details...", false);
        EveAdminRepository.ResultCallback<EveAdminModels.AiExamLookupResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiExamLookupResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiExamLookupResult result) {
                        if (isLookupSnapshotStale(snap)) return;
                        aiLookupInFlight = false;
                        setSuggestLoading(false);
                        hideSuggestionsUi();
                        if (result == null || result.groundingUnavailable || result.officialName.isEmpty()) {
                            showAiFillBanner(
                                    suggestion.conductingBoard,
                                    linkedOfficialVerified,
                                    null,
                                    suggestion.advisoryFifthOptionSuggested);
                            // R8/R31/R5: Pass website URL strictly as discovery seed (webUrl/sourceUrls), never as syllabus URL.
                            if (EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery(
                                    suggestion.officialName,
                                    stagingSyllabusBusy || !stagedSyllabusUrl.isEmpty(),
                                    false)) {
                                List<String> fallbackSrc = new ArrayList<>();
                                if (!suggestion.officialWebsiteUrl.isEmpty()) fallbackSrc.add(suggestion.officialWebsiteUrl);
                                startStageOfficialSyllabusPdf(
                                        "",
                                        suggestion.officialWebsiteUrl,
                                        suggestion.officialName,
                                        fallbackSrc,
                                        suggestion.officialName,
                                        null);
                            }
                            return;
                        }
                        if (result.isMultiPaper()) {
                            // R10: An initially non-bundle suggestion that resolves to a multi-paper exam
                            // MUST discard any early generic unverified/in-flight staged PDF before selection.
                            if (stagingSyllabusBusy || !stagedSyllabusUrl.isEmpty()) {
                                discardStagedSyllabusPdf(false);
                            }
                            suppressSuggestSearch = true;
                            try {
                                applyAiExamLookup(result);
                            } finally {
                                suppressSuggestSearch = false;
                            }
                            return;
                        }
                        suppressSuggestSearch = true;
                        try {
                            applyAiExamLookup(result);
                        } finally {
                            suppressSuggestSearch = false;
                        }
                        String dupName = result.existingMatch != null ? result.existingMatch.name : null;
                        showAiFillBanner(
                                !result.conductingBoard.isEmpty() ? result.conductingBoard : suggestion.conductingBoard,
                                linkedOfficialVerified,
                                dupName,
                                result.advisoryFifthOptionSuggested);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (isLookupSnapshotStale(snap)) return;
                        aiLookupInFlight = false;
                        setSuggestLoading(false);
                        hideSuggestionsUi();
                        showAiFillBanner(
                                suggestion.conductingBoard,
                                linkedOfficialVerified,
                                null,
                                suggestion.advisoryFifthOptionSuggested);
                        // R34/R36: Late AI enrichment failure must NEVER clear an attached/verified PDF,
                        // display a portal timeout, or spam an intrusive error bulletin while discovery proceeds.
                        boolean discoveryActiveOrAttached = stagingSyllabusBusy || !stagedSyllabusUrl.isEmpty();
                        if (discoveryActiveOrAttached) {
                            showSuggestStatus("AI enrichment delayed \u2014 official discovery continues.", false);
                        } else {
                            showSuggestStatus(EveExamDiscoveryCoordinator.classifyHonestError(httpStatus, message), true);
                        }
                        // R8/R31/R5: Gemini failure MUST NOT terminate independent official syllabus discovery.
                        if (EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery(
                                suggestion.officialName,
                                discoveryActiveOrAttached,
                                false)) {
                            List<String> fallbackSrc = new ArrayList<>();
                            if (!suggestion.officialWebsiteUrl.isEmpty()) fallbackSrc.add(suggestion.officialWebsiteUrl);
                            startStageOfficialSyllabusPdf(
                                    "",
                                    suggestion.officialWebsiteUrl,
                                    suggestion.officialName,
                                    fallbackSrc,
                                    suggestion.officialName,
                                    null);
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiExamLookupResult res = repo.exams.lookupExamWithAi(token, payload);
            repo.postSuccess(cb, res);
        });
    }

    // ---------- Pack 10A / S2C Helpers: Locked Credentials, Field Ownership, Callbacks & Option E ----------

    private static String resolveCurrentOwnerUid() {
        try {
            org.telegram.ui.eve.auth.EveUserProfile p = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getCachedProfile();
            return p != null && p.uid != null ? p.uid : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean isCurrentAdminSessionAvailable() {
        try {
            org.telegram.ui.eve.auth.EveUserProfile p = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getCachedProfile();
            // R19: Fail closed when admin profile is missing or profile lookup fails.
            return p != null && p.isAdmin;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private EveAdminExamEditorHelper.CallbackSnapshot captureCallbackSnapshot(int opSeq) {
        return new EveAdminExamEditorHelper.CallbackSnapshot(
                boundOwnerUid, boundAccount, boundAccountGeneration, selectionGeneration, opSeq);
    }

    private boolean isLookupSnapshotStale(@NonNull EveAdminExamEditorHelper.CallbackSnapshot snap) {
        long curGen = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getAccountGeneration(UserConfig.selectedAccount);
        return !snap.matches(
                destroyed,
                isCurrentAdminSessionAvailable(),
                resolveCurrentOwnerUid(),
                UserConfig.selectedAccount,
                curGen,
                selectionGeneration,
                lookupSeq);
    }

    private void markFieldOwner(@NonNull String fieldKey, @NonNull String owner) {
        fieldOwners.put(fieldKey, owner);
    }

    private boolean isFieldManual(@NonNull String fieldKey) {
        return "manual".equals(fieldOwners.get(fieldKey));
    }

    private boolean isFieldProtectedFromAi(@NonNull String fieldKey) {
        return EveAdminExamEditorHelper.isProtectedFromAiOverride(fieldOwners, fieldKey);
    }

    private void clearAutoOwnedFieldsOnScopeChange() {
        suppressDraftSave = true;
        suppressTimeSync = true;
        try {
            if (!isFieldManual("prompt") && promptInput != null) {
                promptInput.setText("");
                lastAutoFilledPrompt = "";
                markFieldOwner("prompt", "none");
            }
            if (!isFieldProtectedFromAi("syllabusOutline") && syllabusOutlineInput != null) {
                syllabusOutlineInput.setText("");
                lastAutoFilledOutline = "";
                markFieldOwner("syllabusOutline", "none");
            }
            if (!isFieldManual("count") && countInput != null) {
                countInput.setText("");
                markFieldOwner("count", "none");
            }
            if (!isFieldManual("totalMarks") && totalMarksInput != null) {
                totalMarksInput.setText("");
                markFieldOwner("totalMarks", "none");
            }
            if (!isFieldManual("minutes") && minutesInput != null) {
                minutesInput.setText("");
                markFieldOwner("minutes", "none");
            }
            if (!isFieldManual("neg")) {
                negativeMarkUnresolved = true;
                customNegVisible = false;
                selectedNeg = "";
                if (customNegInput != null) customNegInput.setText("");
                if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                markFieldOwner("neg", "none");
            }
            if (!isFieldManual("sections")) {
                sections.clear();
                markFieldOwner("sections", "none");
            }
            if (!isFieldProtectedFromAi("syllabusUrl") && syllabusUrlInput != null) {
                syllabusUrlInput.setText("");
                markFieldOwner("syllabusUrl", "none");
            }
            // Official verification never survives a scope change until server re-verifies the new scope.
            linkedOfficialVerified = false;
            linkedVerificationStatus = "unverified";
            selectedOfficialYear = 0;
        } finally {
            suppressTimeSync = false;
            suppressDraftSave = false;
        }
    }

    /**
     * EVE-4B Batch 2.2 (R9): Centralized state invalidation when Exam Name is cleared or edited
     * to a different exam. Clears previous auto-owned Category, selectedOfficialYear, verification
     * state, staged attachment, and stale async callbacks — while preserving deliberate manual user edits.
     */
    private void invalidateIdentityStateOnNameChange(@NonNull String newRawName) {
        cancelPendingSuggest();
        selectionGeneration++;
        lookupSeq++;
        stagedPdfSeq++;
        aiLookupInFlight = false;
        linkedExamActive = false;
        linkedOfficialName = "";
        linkedConductingBoard = "";
        linkedOfficialVerified = false;
        linkedVerificationStatus = "unverified";
        linkedCaptureMethod = "";
        selectedOfficialYear = 0;
        lastAutoFilledName = "";
        lastRenderedOnlineQuery = "";
        lastRenderedCatalogQuery = "";
        renderedExamCardCount = 0;
        onlineSearchHasRenderedResults = false;
        activeBundleSubExams.clear();
        selectedDepartment = "";
        selectedPost = "";
        selectedLevel = "";
        selectedStage = "";
        selectedPaper = "";
        selectedPaperRole = "";
        selectedSubject = "";
        selectedSectionLabel = "";
        stagedSyllabusPageRange = "";
        availableDiscoveryPapers.clear();
        availableDiscoverySubjects.clear();
        stagedSourceUrls.clear();
        pendingDeviceFallbackOfficialUrl = null;
        pendingDeviceFallbackPdfBytes = null;
        pendingReviewResult = null;
        pendingReviewSnap = null;
        reopenReviewAfterPreview = false;

        suppressDraftSave = true;
        try {
            if (!isFieldManual("category")) {
                if (categoryInput != null) categoryInput.setText("");
                initialCategory = "";
                markFieldOwner("category", "none");
            }
        } finally {
            suppressDraftSave = false;
        }
        clearAutoOwnedFieldsOnScopeChange();
        discardStagedSyllabusPdf(true);
        hideAiFillBanner();
        updateLinkedCredentialBar();
    }

    private boolean isTopSyllabusBarActive() {
        String curName = nameInput != null && nameInput.getText() != null
                ? nameInput.getText().toString().trim()
                : initialName.trim();
        boolean hasPdf = (!stagedSyllabusUrl.isEmpty() && !clearPendingSyllabus)
                || (!initialSyllabusFileName.isEmpty() && !clearPendingSyllabus);
        boolean hasSuggestions = suggestionsContainer != null && suggestionsContainer.getVisibility() == View.VISIBLE;
        return EveAdminExamEditorHelper.shouldShowTopSyllabusBar(
                mode == MODE_CREATE_EXAM,
                curName,
                linkedExamActive,
                hasPdf,
                stagingSyllabusBusy || recheckSyllabusBusy,
                !stagedSyllabusStatusNote.isEmpty(),
                hasSuggestions);
    }

    private boolean isCallbackSnapshotStale(@NonNull EveAdminExamEditorHelper.CallbackSnapshot snap, int currentOpSeq) {
        long curGen = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getAccountGeneration(UserConfig.selectedAccount);
        return !snap.matches(
                destroyed,
                isCurrentAdminSessionAvailable(),
                resolveCurrentOwnerUid(),
                UserConfig.selectedAccount,
                curGen,
                selectionGeneration,
                currentOpSeq);
    }

    private void loadReopenedSyllabusMeta(@NonNull String examId) {
        final String cleanId = examId.trim();
        if (cleanId.isEmpty()) return;
        final int seq = ++metaLoadSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot snap = captureCallbackSnapshot(seq);
        EveAdminRepository.ResultCallback<EveAdminModels.OfficialSyllabusMeta> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.OfficialSyllabusMeta>() {
                    @Override
                    public void onSuccess(EveAdminModels.OfficialSyllabusMeta meta) {
                        if (isCallbackSnapshotStale(snap, metaLoadSeq)) return;
                        if (meta == null) return;
                        if (!meta.boardName.isEmpty() && linkedConductingBoard.isEmpty()) linkedConductingBoard = meta.boardName;
                        if (!meta.department.isEmpty() && selectedDepartment.isEmpty()) selectedDepartment = meta.department;
                        if (!meta.post.isEmpty() && selectedPost.isEmpty()) selectedPost = meta.post;
                        if (!meta.level.isEmpty() && selectedLevel.isEmpty()) selectedLevel = meta.level;
                        if (!meta.stage.isEmpty() && selectedStage.isEmpty()) selectedStage = meta.stage;
                        if (!meta.paper.isEmpty() && selectedPaper.isEmpty()) selectedPaper = meta.paper;
                        if (!meta.paperRole.isEmpty() && selectedPaperRole.isEmpty()) selectedPaperRole = meta.paperRole;
                        if (!meta.subject.isEmpty() && selectedSubject.isEmpty()) selectedSubject = meta.subject;
                        if (!meta.sectionLabel.isEmpty() && selectedSectionLabel.isEmpty()) selectedSectionLabel = meta.sectionLabel;
                        if (meta.officialYear >= 1990 && selectedOfficialYear <= 0) selectedOfficialYear = meta.officialYear;
                        if (!meta.syllabusPageRange.isEmpty() && stagedSyllabusPageRange.isEmpty()) {
                            stagedSyllabusPageRange = meta.syllabusPageRange;
                        }
                        if (meta.revoked || !meta.isLatest) {
                            stagedVerificationStatus = "unverified";
                            updateVerificationStatusAndRefreshUi("unverified", "");
                            if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                BulletinFactory.of(EveAdminExamEditorFragment.this)
                                        .createErrorBulletin(LocaleController.getString(R.string.EveSyllabusRevokedCleared))
                                        .show();
                            }
                        } else {
                            stagedVerificationStatus = meta.verificationStatus;
                            updateVerificationStatusAndRefreshUi(
                                    meta.officialVerified ? "verified_official" : meta.verificationStatus,
                                    meta.captureMethod);
                        }
                        updateStagedPdfBarUi();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        // Keep neutral unverified status on metadata fetch error.
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.OfficialSyllabusMeta meta = repo.exams.fetchExamOfficialSyllabusMeta(token, cleanId);
            repo.postSuccess(cb, meta);
        });
    }

    private void clearLinkedOfficialExam(boolean focusSearch) {
        selectionGeneration++;
        lookupSeq++;
        aiLookupInFlight = false;
        linkedExamActive = false;
        linkedOfficialName = "";
        linkedConductingBoard = "";
        linkedOfficialVerified = false;
        linkedVerificationStatus = "unverified";
        linkedCaptureMethod = "";
        aiFillBannerBoard = "";
        aiFillBannerDuplicateName = null;
        aiFillBannerOptionEAdvisory = false;
        lastAutoFilledName = "";
        activeBundleSubExams.clear();
        selectedDepartment = "";
        selectedPost = "";
        selectedLevel = "";
        selectedStage = "";
        selectedPaper = "";
        selectedPaperRole = "";
        selectedSubject = "";
        selectedSectionLabel = "";
        stagedSyllabusPageRange = "";
        availableDiscoveryPapers.clear();
        availableDiscoverySubjects.clear();
        stagedSourceUrls.clear();
        pendingDeviceFallbackOfficialUrl = null;
        pendingDeviceFallbackPdfBytes = null;
        pendingReviewResult = null;
        pendingReviewSnap = null;
        reopenReviewAfterPreview = false;
        clearAutoOwnedFieldsOnScopeChange();
        discardStagedSyllabusPdf(true);
        hideAiFillBanner();
        updateLinkedCredentialBar();
        if (focusSearch && nameInput != null) {
            EditTextBoldCursor et = nameInput.getEditText();
            if (et != null) {
                et.requestFocus();
                et.setSelection(et.length());
            }
        }
    }

    private void updateLinkedCredentialBar() {
        if (linkedCredentialBar == null || linkedCredentialTextView == null) return;
        if (!linkedExamActive || linkedOfficialName.isEmpty()) {
            linkedCredentialBar.setVisibility(View.GONE);
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        String verStatus = linkedOfficialVerified ? "verified_official" : linkedVerificationStatus;
        String verLabel = EveAdminExamEditorHelper.formatVerificationBadgeLabel(verStatus, linkedCaptureMethod);
        StringBuilder sb = new StringBuilder();
        sb.append(linkedOfficialName);
        if (!linkedConductingBoard.isEmpty()) {
            sb.append(" \u2022 ").append(linkedConductingBoard);
        }
        sb.append(" \u2022 ").append(verLabel);
        linkedCredentialTextView.setText(sb.toString());
        linkedCredentialTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        int accentKey = "verified_official".equals(verStatus)
                ? Theme.key_windowBackgroundWhiteGreenText
                : ("admin_uploaded".equals(verStatus)
                        ? Theme.key_windowBackgroundWhiteBlueText
                        : Theme.key_color_orange);
        int accent = Theme.getColor(accentKey, rp);
        linkedCredentialBar.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.12f)));
        if (linkedCredentialSwitchBtn != null) {
            linkedCredentialSwitchBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        }
        linkedCredentialBar.setVisibility(View.VISIBLE);
    }

    private void toggleOptionE(boolean enable) {
        int currentTyped = parseBoundedPositive(textOr(minutesInput, ""), 0);
        if (currentTyped > 0) {
            baseTimeLimitMinutes = EveAdminExamEditorHelper.computeBaseTimeLimit(
                    currentTyped, omrExtraMinutesValue, omrFifthOptionEnabled);
        }
        int parsedExtra = parseBoundedPositive(textOr(extraMinutesInput, ""), -1);
        if (parsedExtra >= 0) {
            omrExtraMinutesValue = Math.min(60, parsedExtra);
        } else if (omrExtraMinutesValue <= 0) {
            omrExtraMinutesValue = 10;
        }
        omrFifthOptionEnabled = enable;
        if (omrToggleCell != null) {
            omrToggleCell.setChecked(enable);
        }
        if (omrContainer != null) {
            omrContainer.setVisibility(enable ? View.VISIBLE : View.GONE);
        }
        if (enable && extraMinutesInput != null && TextUtils.isEmpty(textOr(extraMinutesInput, ""))) {
            suppressTimeSync = true;
            try {
                extraMinutesInput.setText(String.valueOf(omrExtraMinutesValue));
            } finally {
                suppressTimeSync = false;
            }
        }
        syncMinutesInputFromBase();
        refreshLiveSummary();
        persistDraftSafely();
    }

    private void syncMinutesInputFromBase() {
        int effective = EveAdminExamEditorHelper.computeEffectiveTimeLimit(
                baseTimeLimitMinutes, omrExtraMinutesValue, omrFifthOptionEnabled);
        if (minutesInput != null) {
            suppressTimeSync = true;
            try {
                minutesInput.setText(String.valueOf(effective));
                if (minutesInput.hasFocus()) {
                    minutesInput.setSelection(minutesInput.length());
                }
            } finally {
                suppressTimeSync = false;
            }
        }
        updateOmrTimeBreakdownUi();
    }

    private void updateOmrTimeBreakdownUi() {
        if (omrTimeBreakdownView == null) return;
        String text = EveAdminExamEditorHelper.formatOptionETimeBreakdown(
                baseTimeLimitMinutes, omrExtraMinutesValue, omrFifthOptionEnabled);
        if (text.isEmpty()) {
            omrTimeBreakdownView.setVisibility(View.GONE);
        } else {
            omrTimeBreakdownView.setText(text);
            omrTimeBreakdownView.setVisibility(View.VISIBLE);
        }
    }

    private void discardStagedSyllabusPdf(boolean clearNote) {
        stagedPdfSeq++;
        cancelAndClearActiveDeviceFallbackHandle();
        stagingSyllabusBusy = false;
        stagedInFlightKey = "";
        stagedAttachedScopeKey = "";
        stagedSyllabusUrl = "";
        stagedSyllabusFileName = "";
        stagedOfficialSyllabusUrl = "";
        stagedSyllabusSizeBytes = 0L;
        stagedSyllabusSha256 = "";
        stagedVerificationStatus = "unverified";
        stagedCaptureMethod = "";
        stagedSyllabusPageRange = "";
        stagedFailureReason = "";
        stagedDocType = "";
        stagedPage1Heading = "";
        stagedMirrorSourceUrl = "";
        stagedGateRejectReason = "";
        stagedDiscoveryStatus = "";
        stagedDocumentId = "";
        stagedSourceKind = "";
        stagedRecommendedPortalUrl = "";
        cachedStagedPdfFile = null;
        viewingStagedPdf = false;
        stagedSyllabusStatusNote = "";
        stagedExtractedCredentials = null;
        stagedCredentialConflicts.clear();
        // R0a: Invalidate stale PDF-derived ownership while preserving manual edits/clears.
        EveAdminExamEditorHelper.clearPdfFieldOwners(fieldOwners);
        updateStagedPdfBarUi();
    }

    /**
     * R1: Apply deterministic PDF-extracted written examination credentials using strict precedence:
     * verified/authoritative PDF evidence overrides conflicting AI ("auto") suggestions while manual
     * administrator edits are NEVER overwritten and conflicts/warnings are surfaced for review.
     */
    private void applyExtractedPdfCredentials(@NonNull EveAdminModels.StagedSyllabusResult result) {
        EveAdminModels.ExtractedWrittenCredentials creds = result.extractedCredentials;
        if (creds == null) {
            return;
        }
        stagedExtractedCredentials = creds;
        stagedCredentialConflicts.clear();
        boolean isAuthoritativePdf = result.isAuthoritativelyVerified();
        EveAdminExamEditorHelper.PdfCredentialMergeResult merge =
                EveAdminExamEditorHelper.resolveExtractedPdfCredentials(
                        creds,
                        isAuthoritativePdf,
                        fieldOwners,
                        countInput != null ? textOr(countInput, "") : "",
                        totalMarksInput != null ? textOr(totalMarksInput, "") : "",
                        minutesInput != null ? textOr(minutesInput, "") : "",
                        customNegVisible ? textOr(customNegInput, "") : selectedNeg,
                        sections.size());
        stagedCredentialConflicts.addAll(merge.conflicts);
        if (!merge.warnings.isEmpty()) {
            for (String w : merge.warnings) {
                if (!stagedCredentialConflicts.contains(w)) {
                    stagedCredentialConflicts.add(w);
                }
            }
        }
        suppressDraftSave = true;
        suppressTimeSync = true;
        try {
            if (merge.applyQuestionCount != null && countInput != null) {
                countInput.setText(String.valueOf(merge.applyQuestionCount));
                markFieldOwner("count", isAuthoritativePdf ? "pdf_verified" : "pdf_extracted");
            }
            if (merge.applyTotalMarks != null && totalMarksInput != null) {
                totalMarksInput.setText(EveAdminModels.MarkingRules.formatCompactNumber(merge.applyTotalMarks));
                markFieldOwner("totalMarks", isAuthoritativePdf ? "pdf_verified" : "pdf_extracted");
            }
            if (merge.applyTimeLimitMinutes != null && minutesInput != null) {
                baseTimeLimitMinutes = Math.max(1, Math.min(600, merge.applyTimeLimitMinutes));
                minutesInput.setText(String.valueOf(baseTimeLimitMinutes));
                markFieldOwner("minutes", isAuthoritativePdf ? "pdf_verified" : "pdf_extracted");
            }
            if (merge.applyNegativeMark != null) {
                String negTxt = merge.applyNegativeMark.trim();
                negativeMarkUnresolved = false;
                if (isPresetValue(NEG_PRESETS, negTxt)) {
                    customNegVisible = false;
                    selectedNeg = negTxt;
                    if (customNegInput != null) customNegInput.setText("");
                    if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
                } else {
                    customNegVisible = true;
                    selectedNeg = negTxt;
                    if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
                    if (customNegInput != null) customNegInput.setText(negTxt);
                }
                markFieldOwner("neg", isAuthoritativePdf ? "pdf_verified" : "pdf_extracted");
            }
            if (merge.applySections && !creds.sections.isEmpty()) {
                sections.clear();
                for (int i = 0; i < creds.sections.size(); i++) {
                    sections.add(creds.sections.get(i).toExamSectionItem(i));
                }
                expandSections = true;
                // R0a: Assign PDF ownership to sections so late AI lookup cannot wipe them.
                markFieldOwner("sections", isAuthoritativePdf ? "pdf_verified" : "pdf_extracted");
            }
        } finally {
            suppressTimeSync = false;
            suppressDraftSave = false;
        }
        if (merge.hasAnyAutoUpdate()) {
            Theme.ResourcesProvider rp = getResourceProvider();
            updateOmrTimeBreakdownUi();
            updateNegChipStyles(rp);
            syncDoneButtonState();
            refreshLiveSummary();
            persistDraftSafely();
        }
        if (merge.reviewRequired || !merge.conflicts.isEmpty()) {
            String summary = !merge.conflicts.isEmpty()
                    ? merge.conflicts.get(0)
                    : "PDF credentials need manual review before saving.";
            stagedSyllabusStatusNote = "Review PDF credentials: " + summary
                    + (merge.conflicts.size() > 1 ? " (+" + (merge.conflicts.size() - 1) + " more)" : "");
            if (BulletinFactory.canShowBulletin(this)) {
                BulletinFactory.of(this).createSimpleBulletin(
                        R.raw.info,
                        stagedSyllabusStatusNote).show();
            }
        } else if (merge.hasAnyAutoUpdate() && BulletinFactory.canShowBulletin(this)) {
            String srcLabel = isAuthoritativePdf ? "verified PDF" : "attached PDF";
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.contact_check,
                    "Applied exam pattern from " + srcLabel
                            + (creds.sourcePages.isEmpty() ? "" : (" (p." + creds.sourcePages.get(0) + ")"))).show();
        }
    }

    private String resolveEditModeExamId() {
        return (mode == MODE_EDIT_EXAM && existing != null && existing.id != null) ? existing.id.trim() : "";
    }

    private EveAdminModels.SyllabusIdentityRequest buildCurrentIdentityRequest() {
        int year = selectedOfficialYear >= 1990
                ? selectedOfficialYear
                : parseBoundedPositive(textOr(officialYearInput, initialOfficialYear), 0);
        return new EveAdminModels.SyllabusIdentityRequest(
                linkedConductingBoard,
                selectedDepartment,
                selectedPost,
                selectedLevel,
                selectedStage,
                selectedPaper,
                selectedPaperRole,
                selectedSubject,
                selectedSectionLabel,
                year,
                stagedSyllabusPageRange,
                false,
                resolveEditModeExamId());
    }

    private String currentTargetExamName() {
        if (!linkedOfficialName.isEmpty()) return linkedOfficialName;
        return (nameInput != null && nameInput.getText() != null)
                ? EveAnimatedEmojiHelper.encode(nameInput.getText()).trim()
                : "";
    }

    /**
     * R17/Package E: Single Telegram-native recycled choice picker (RecyclerListView + SelectionAdapter)
     * replacing eager ScrollView/removeAllViews row rebuilding in both paper and subject pickers.
     */
    private void showRecycledChoicePickerDialog(
            @NonNull String title,
            @NonNull String searchHint,
            @NonNull List<String> allChoices,
            @Nullable String currentSelection,
            @NonNull EveExamDiscoveryCoordinator.ChoiceSelectedListener onSelected) {
        Activity act = getParentActivity();
        if (act == null || allChoices.isEmpty()) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final List<String> source = new ArrayList<>(allChoices);
        final List<String> filtered = new ArrayList<>(source);
        final String cur = currentSelection != null ? currentSelection.trim() : "";

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(16), dp(8), dp(16), dp(8));

        final AlertDialog[] holder = new AlertDialog[1];
        final RecyclerListView recycler = new RecyclerListView(act, rp);
        recycler.setLayoutManager(new LinearLayoutManager(act, LinearLayoutManager.VERTICAL, false));
        final RecyclerListView.SelectionAdapter adapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder viewHolder) {
                return true;
            }

            @Override
            public int getItemCount() {
                return filtered.size();
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                TextView row = new TextView(parent.getContext());
                row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
                row.setPadding(dp(12), dp(12), dp(12), dp(12));
                row.setBackground(Theme.getSelectorDrawable(false));
                row.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(row);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
                if (position < 0 || position >= filtered.size()) return;
                TextView row = (TextView) viewHolder.itemView;
                String item = filtered.get(position);
                String trimmed = item != null ? item.trim() : "";
                boolean isSel = !cur.isEmpty() && trimmed.equalsIgnoreCase(cur);
                row.setText(trimmed);
                row.setContentDescription(trimmed + (isSel ? ", selected" : ""));
                row.setTextColor(Theme.getColor(
                        isSel ? Theme.key_windowBackgroundWhiteBlueText : Theme.key_dialogTextBlack, rp));
            }
        };
        recycler.setAdapter(adapter);
        recycler.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= filtered.size()) return;
            String chosen = filtered.get(position);
            if (holder[0] != null) holder[0].dismiss();
            if (destroyed || chosen == null || chosen.trim().isEmpty()) return;
            onSelected.onSelected(chosen.trim());
        });

        if (source.size() > 6) {
            EditTextBoldCursor searchEt = new EditTextBoldCursor(act);
            searchEt.setHint(searchHint);
            searchEt.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            searchEt.setHintTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
            searchEt.setSingleLine(true);
            searchEt.setPadding(dp(10), dp(8), dp(10), dp(8));
            searchEt.setBackground(Theme.createRoundRectDrawable(
                    dp(8), Theme.multAlpha(Theme.getColor(Theme.key_divider, rp), 0.3f)));
            searchEt.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    filtered.clear();
                    filtered.addAll(EveExamDiscoveryCoordinator.filterPickerChoices(
                            source, s != null ? s.toString() : ""));
                    adapter.notifyDataSetChanged();
                }
            });
            container.addView(searchEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }
        int listHeight = Math.min(dp(320), dp(48 * Math.min(source.size(), 6)));
        container.addView(recycler, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, listHeight));

        AlertDialog dialog = new AlertDialog.Builder(act, rp)
                .setTitle(title)
                .setView(container)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        holder[0] = dialog;
        dialog.show();
    }

    private void showDiscoveryPaperPicker() {
        if (availableDiscoveryPapers.isEmpty()) return;
        showRecycledChoicePickerDialog(
                LocaleController.getString(R.string.EveSyllabusSelectPaperTitle),
                "Search papers\u2026",
                availableDiscoveryPapers,
                selectedPaper,
                nextPaper -> {
                    if (!nextPaper.equalsIgnoreCase(selectedPaper)) {
                        // R1: If backed by multi-paper candidates, bind exclusively the matched sub-paper!
                        if (lastMultiPaperLookupResult != null && !availablePaperCandidates.isEmpty()) {
                            for (EveAdminModels.AiExamSubPaper cand : availablePaperCandidates) {
                                String candLabel = !cand.examName.isEmpty() ? cand.examName : cand.paper;
                                if (nextPaper.equalsIgnoreCase(candLabel) || nextPaper.equalsIgnoreCase(cand.paper)) {
                                    applyAiExamSubPaper(lastMultiPaperLookupResult, cand);
                                    return;
                                }
                            }
                        }
                        // R2: Bump selectionGeneration, NEVER reuse previous paperRole, clear incompatible scope/credentials.
                        selectionGeneration++;
                        selectedPaper = nextPaper;
                        selectedPaperRole = "";
                        selectedSubject = "";
                        selectedSectionLabel = "";
                        stagedSyllabusPageRange = "";
                        final String priorOfficialUrl = stagedOfficialSyllabusUrl;
                        final List<String> priorSourceUrls = new ArrayList<>(stagedSourceUrls);
                        clearAutoOwnedFieldsOnScopeChange();
                        discardStagedSyllabusPdf(false);
                        updateLinkedCredentialBar();
                        updateList();
                        String effName = currentTargetExamName();
                        startStageOfficialSyllabusPdf(
                                priorOfficialUrl, "", effName, priorSourceUrls, effName, null);
                    }
                });
    }

    private void showDiscoverySubjectPicker() {
        if (availableDiscoverySubjects.isEmpty()) return;
        showRecycledChoicePickerDialog(
                LocaleController.getString(R.string.EveSyllabusSelectSubjectTitle),
                LocaleController.getString(R.string.EveSyllabusSearchSubjectsHint),
                availableDiscoverySubjects,
                selectedSubject,
                subj -> {
                    if (!subj.equalsIgnoreCase(selectedSubject)) {
                        // R1/R2: If matching subject-paper candidate exists, bind strictly its own credentials.
                        if (lastMultiPaperLookupResult != null && !availablePaperCandidates.isEmpty()) {
                            for (EveAdminModels.AiExamSubPaper cand : availablePaperCandidates) {
                                boolean paperMatches = selectedPaper.isEmpty()
                                        || cand.paper.isEmpty()
                                        || selectedPaper.equalsIgnoreCase(cand.paper)
                                        || selectedPaper.equalsIgnoreCase(cand.examName);
                                if (paperMatches && subj.equalsIgnoreCase(cand.subject)) {
                                    applyAiExamSubPaper(lastMultiPaperLookupResult, cand);
                                    return;
                                }
                            }
                        }
                        // Invalidate previous subject-specific attachment, page range, section label & auto-owned credentials.
                        selectionGeneration++;
                        selectedSectionLabel = "";
                        stagedSyllabusPageRange = "";
                        discardStagedSyllabusPdf(false);
                        clearAutoOwnedFieldsOnScopeChange();
                        selectedSubject = subj;
                        selectedPaperRole = "subject_specific";
                        updateLinkedCredentialBar();
                        updateList();
                        String effName = currentTargetExamName();
                        startStageOfficialSyllabusPdf(
                                "", "", effName, Collections.emptyList(), effName, null);
                    }
                });
    }

    private void startStageOfficialSyllabusPdf(
            @NonNull String officialSyllabusUrl,
            @NonNull String officialWebsiteUrl,
            @NonNull String preferredLabel) {
        startStageOfficialSyllabusPdf(officialSyllabusUrl, officialWebsiteUrl, preferredLabel, null, preferredLabel, null);
    }

    private void startStageOfficialSyllabusPdf(
            @NonNull String officialSyllabusUrl,
            @NonNull String officialWebsiteUrl,
            @NonNull String preferredLabel,
            @Nullable List<String> sourceUrls,
            @Nullable String examName,
            @Nullable byte[] preFetchedPdfBytes) {
        startStageOfficialSyllabusPdf(
                officialSyllabusUrl, officialWebsiteUrl, preferredLabel, sourceUrls, examName, preFetchedPdfBytes, null);
    }

    private void startStageOfficialSyllabusPdf(
            @NonNull String officialSyllabusUrl,
            @NonNull String officialWebsiteUrl,
            @NonNull String preferredLabel,
            @Nullable List<String> sourceUrls,
            @Nullable String examName,
            @Nullable byte[] preFetchedPdfBytes,
            @Nullable String explicitCaptureMethod) {
        startStageOfficialSyllabusPdf(
                officialSyllabusUrl, officialWebsiteUrl, preferredLabel, sourceUrls, examName,
                preFetchedPdfBytes, explicitCaptureMethod, null);
    }

    private void applyStagedSyllabusSuccess(
            @NonNull EveAdminModels.StagedSyllabusResult result,
            @NonNull String safeFileName,
            @NonNull String effectiveExamName,
            @Nullable String fallbackOfficialUrl,
            @Nullable String fallbackCaptureMethod) {
        stagingSyllabusBusy = false;
        cachedStagedPdfFile = null;
        stagedSyllabusUrl = result.syllabusUrl;
        stagedSyllabusFileName = !result.syllabusFileName.isEmpty() ? result.syllabusFileName : safeFileName;
        String candidateOfficial = !result.officialSyllabusUrl.isEmpty()
                ? result.officialSyllabusUrl
                : (fallbackOfficialUrl != null ? fallbackOfficialUrl.trim() : "");
        boolean validHttpsWebSource = "web_source".equals(result.getSourceKind())
                && candidateOfficial.startsWith("https://")
                && candidateOfficial.length() <= 2048;
        // R15/Batch 1.7 R5: Never allow an unverified seed URL to masquerade as verified officialSyllabusUrl;
        // keep canonical HTTPS web_source URLs honestly labelled as admin_uploaded/web_source.
        stagedOfficialSyllabusUrl = !candidateOfficial.isEmpty()
                && (validHttpsWebSource
                    || EveExamDiscoveryCoordinator.isDirectDocumentUrl(candidateOfficial)
                    || (result.isAuthoritativelyVerified() && EvePdfHelper.isAllowlistedOfficialUrl(candidateOfficial)))
                ? candidateOfficial : "";
        stagedSyllabusSizeBytes = result.sizeBytes;
        stagedSyllabusSha256 = result.sha256;
        stagedVerificationStatus = EveAdminModels.normalizeOfficialVerificationStatus(result.verificationStatus);
        String resolvedCap = !result.captureMethod.isEmpty()
                ? result.captureMethod
                : (fallbackCaptureMethod != null ? fallbackCaptureMethod.trim() : "admin_upload");
        stagedCaptureMethod = resolvedCap;
        stagedSyllabusPageRange = result.syllabusPageRange;
        stagedDiscoveryStatus = result.discoveryStatus;
        stagedDocumentId = result.documentId;
        stagedSourceKind = !result.getSourceKind().isEmpty()
                ? result.getSourceKind()
                : (EvePdfHelper.isAllowlistedOfficialUrl(stagedOfficialSyllabusUrl) ? "official_allowlisted" : "");
        stagedRecommendedPortalUrl = result.recommendedPortalUrl;
        stagedDocType = result.docType;
        stagedPage1Heading = result.page1Heading;
        stagedMirrorSourceUrl = result.mirrorSourceUrl;
        if (!result.post.isEmpty() && selectedPost.isEmpty()) selectedPost = result.post;
        if (!result.level.isEmpty() && selectedLevel.isEmpty()) selectedLevel = result.level;
        if (!result.department.isEmpty() && selectedDepartment.isEmpty()) selectedDepartment = result.department;
        if (!result.subject.isEmpty() && selectedSubject.isEmpty()) selectedSubject = result.subject;
        if (!result.paper.isEmpty() && selectedPaper.isEmpty()) selectedPaper = result.paper;
        if (!result.stage.isEmpty() && selectedStage.isEmpty()) selectedStage = result.stage;
        if (!result.paperRole.isEmpty() && selectedPaperRole.isEmpty()) selectedPaperRole = result.paperRole;
        if (!result.sectionLabel.isEmpty() && selectedSectionLabel.isEmpty()) selectedSectionLabel = result.sectionLabel;
        if (result.officialYear >= 1990 && selectedOfficialYear <= 0) selectedOfficialYear = result.officialYear;
        if (result.officialYear >= 1990 && officialYearInput != null && !isFieldManual("officialYear")) {
            officialYearInput.setText(String.valueOf(result.officialYear));
            markFieldOwner("officialYear", "pdf_verified");
        }
        stagedGateRejectReason = "";
        stagedFailureReason = "";
        stagedSyllabusStatusNote = "";
        expandSyllabus = true;
        if (result.isAuthoritativelyVerified() && !stagedOfficialSyllabusUrl.isEmpty()) {
            linkedExamActive = true;
            if (linkedOfficialName.isEmpty() && !effectiveExamName.isEmpty()) {
                linkedOfficialName = effectiveExamName;
            }
            if (nameInput != null && !isFieldProtectedFromAi("name")) {
                suppressSuggestSearch = true;
                try {
                    String displayName = EveAdminExamEditorHelper.suggestShortDisplayName(effectiveExamName);
                    lastAutoFilledName = displayName;
                    nameInput.setText(displayName);
                    markFieldOwner("name", "auto");
                } finally {
                    suppressSuggestSearch = false;
                }
            }
            if (syllabusUrlInput != null && !isFieldManual("syllabusUrl")) {
                syllabusUrlInput.setText(stagedOfficialSyllabusUrl);
                markFieldOwner("syllabusUrl", "pdf_verified");
            }
            if (linkedConductingBoard.isEmpty() && !result.boardName.isEmpty()) {
                linkedConductingBoard = result.boardName;
            }
        } else if (syllabusUrlInput != null
                && TextUtils.isEmpty(textOr(syllabusUrlInput, ""))
                && !isFieldManual("syllabusUrl")
                && !stagedOfficialSyllabusUrl.isEmpty()
                && (validHttpsWebSource || EveExamDiscoveryCoordinator.isDirectDocumentUrl(stagedOfficialSyllabusUrl))) {
            syllabusUrlInput.setText(stagedOfficialSyllabusUrl);
            markFieldOwner("syllabusUrl", "auto");
        }
        // R5: Always clear stale removal flag after a successful replacement or review attach.
        clearPendingSyllabus = false;
        // EVE-4B Batch 2.1 (R6): Auto-fill Syllabus Outline & Category from verified extraction
        // while strictly preserving any manual user edits.
        String extractedOutline = result.getSyllabusOutline();
        if (extractedOutline != null && !extractedOutline.trim().isEmpty()
                && syllabusOutlineInput != null && !isFieldManual("syllabusOutline")) {
            String cleanOutline = extractedOutline.trim();
            if (cleanOutline.length() > 4000) cleanOutline = cleanOutline.substring(0, 4000).trim();
            suppressDraftSave = true;
            try {
                syllabusOutlineInput.setText(cleanOutline);
                lastAutoFilledOutline = cleanOutline;
                markFieldOwner("syllabusOutline", result.isAuthoritativelyVerified() ? "pdf_verified" : "auto");
            } finally {
                suppressDraftSave = false;
            }
        }
        if (!isFieldManual("category") && TextUtils.isEmpty(textOr(categoryInput, initialCategory))) {
            String inferredCat = EveExamDiscoveryCoordinator.inferCategoryFromIdentity(
                    effectiveExamName + " " + linkedConductingBoard + " " + result.boardName);
            if (!inferredCat.isEmpty()) {
                suppressDraftSave = true;
                try {
                    if (categoryInput != null) categoryInput.setText(inferredCat);
                    else initialCategory = inferredCat;
                    markFieldOwner("category", "auto");
                } finally {
                    suppressDraftSave = false;
                }
            }
        }
        stagedAttachedScopeKey = buildCurrentIdentityRequest().buildRequestKey(currentTargetExamName(), "");
        applyExtractedPdfCredentials(result);
        updateVerificationStatusAndRefreshUi(stagedVerificationStatus, stagedCaptureMethod);
        updateStagedPdfBarUi();
        persistDraftSafely();
        updateList();
    }

    private boolean startStageOfficialSyllabusPdf(
            @NonNull String officialSyllabusUrl,
            @NonNull String officialWebsiteUrl,
            @NonNull String preferredLabel,
            @Nullable List<String> sourceUrls,
            @Nullable String examName,
            @Nullable byte[] preFetchedPdfBytes,
            @Nullable String explicitCaptureMethod,
            @Nullable String precomputedSha256Hex) {
        if (destroyed) return false;
        // R2: Raw downloads and non-WebView uploads must honestly use admin_upload; only genuine WebView captures use webview_capture.
        final String effectiveCaptureMethod =
                "webview_capture".equals(explicitCaptureMethod) ? "webview_capture" : "admin_upload";
        final String sylUrl = EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(officialSyllabusUrl, officialWebsiteUrl);
        final String webUrl = officialWebsiteUrl.trim();
        final List<String> candidateUrls = new ArrayList<>();
        if (!sylUrl.isEmpty()) candidateUrls.add(sylUrl);
        if (sourceUrls != null) {
            for (String s : sourceUrls) {
                if (s != null && !s.trim().isEmpty() && !candidateUrls.contains(s.trim())) {
                    candidateUrls.add(s.trim());
                }
            }
        }
        if (!webUrl.isEmpty() && !candidateUrls.contains(webUrl)) candidateUrls.add(webUrl);
        final String effectiveExamName = !TextUtils.isEmpty(examName) ? examName.trim() : preferredLabel.trim();
        // S2C R6: Allow name-only official discovery with zero candidate URLs.
        if (effectiveExamName.isEmpty() && candidateUrls.isEmpty() && preFetchedPdfBytes == null) return false;

        // R5: Include selected portal URL in request key so switching between portals never collides or drops requests.
        final String primaryTargetUrl = !sylUrl.isEmpty()
                ? sylUrl
                : (!webUrl.isEmpty()
                        ? webUrl
                        : (!candidateUrls.isEmpty() ? candidateUrls.get(0) : ""));
        final EveAdminModels.SyllabusIdentityRequest identitySnapshot = buildCurrentIdentityRequest();
        final String baseRequestKey = identitySnapshot.buildRequestKey(effectiveExamName, primaryTargetUrl);
        // R5/R0b: Prefer SHA-256 computed off the UI thread so large PDFs never stall main thread.
        final String requestKey;
        if (preFetchedPdfBytes != null) {
            requestKey = !TextUtils.isEmpty(precomputedSha256Hex)
                    ? EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey(baseRequestKey, precomputedSha256Hex)
                    : EveAdminExamEditorHelper.buildPreFetchedPdfRequestKey(baseRequestKey, preFetchedPdfBytes);
        } else {
            requestKey = baseRequestKey;
        }
        if (stagingSyllabusBusy && !requestKey.isEmpty() && requestKey.equals(stagedInFlightKey)) {
            return false;
        }
        if (!stagedSyllabusUrl.isEmpty() && !requestKey.isEmpty() && requestKey.equals(stagedInFlightKey)) {
            return false;
        }

        final int seq = ++stagedPdfSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot stageSnap = captureCallbackSnapshot(seq);
        stagingSyllabusBusy = true;
        stagedInFlightKey = requestKey;
        final String scopeKey = identitySnapshot.buildRequestKey(effectiveExamName, "");
        final boolean retainPrior = !stagedSyllabusUrl.isEmpty() && scopeKey.equals(stagedAttachedScopeKey);
        if (!retainPrior) {
            stagedSyllabusUrl = "";
            stagedSyllabusFileName = "";
            stagedOfficialSyllabusUrl = "";
            stagedSyllabusSizeBytes = 0L;
            stagedSyllabusSha256 = "";
            stagedDiscoveryStatus = "";
            stagedDocumentId = "";
            stagedSourceKind = "";
            stagedRecommendedPortalUrl = "";
        }
        stagedSourceUrls.clear();
        stagedSourceUrls.addAll(candidateUrls);
        cachedStagedPdfFile = null;
        stagedSyllabusStatusNote = "";
        expandSyllabus = true;
        updateStagedPdfBarUi();

        final String safeFileName = EvePdfHelper.buildReadableExamSyllabusFileName(effectiveExamName);
        final boolean hasPreFetchedPdf = preFetchedPdfBytes != null
                && EvePdfHelper.validateOfficialPdfBytes(preFetchedPdfBytes).isEmpty();

        EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.StagedSyllabusResult result) {
                        if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                        if (result != null && result.staged && !result.syllabusUrl.isEmpty()) {
                            applyStagedSyllabusSuccess(result, safeFileName, effectiveExamName, "", effectiveCaptureMethod);
                            return;
                        }
                        if (result != null && result.isPendingReview() && result.getAvailableExams().isEmpty()) {
                            // EVE-4B Batch 2.1 (R1): Never auto-popup "Review Unverified PDF" on unverified/rejected PDFs.
                            stagingSyllabusBusy = false;
                            stagedInFlightKey = "";
                            stagedRecommendedPortalUrl = result.recommendedPortalUrl;
                            stagedDiscoveryStatus = "official_document_unavailable";
                            stagedSyllabusStatusNote = !result.reason.isEmpty()
                                    ? result.reason
                                    : "Couldn't verify an official syllabus for this exam. Open Official Site · Pick PDF · Retry.";
                            updateStagedPdfBarUi();
                            return;
                        }
                        if (result != null && !result.getAvailableExams().isEmpty() && !destroyed) {
                            stagingSyllabusBusy = false;
                            stagedInFlightKey = "";
                            stagedRecommendedPortalUrl = result.recommendedPortalUrl;
                            stagedSyllabusStatusNote = "Select an official examination.";
                            updateStagedPdfBarUi();
                            final List<String> examOptions = result.getAvailableExams();
                            showRecycledChoicePickerDialog("Select examination", "Search examinations…",
                                    examOptions, "", selected -> {
                                        if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                                        selectionGeneration++;
                                        linkedOfficialName = selected;
                                        if (nameInput != null) {
                                            suppressSuggestSearch = true;
                                            suppressDraftSave = true;
                                            try {
                                                nameInput.setText(EveAdminExamEditorHelper.suggestShortDisplayName(selected));
                                                markFieldOwner("name", "manual");
                                            } finally {
                                                suppressSuggestSearch = false;
                                                suppressDraftSave = false;
                                            }
                                        }
                                        linkedExamActive = false;
                                        linkedOfficialVerified = false;
                                        selectedPaper = "";
                                        selectedSubject = "";
                                        selectedPost = "";
                                        selectedStage = "";
                                        selectedOfficialYear = 0;
                                        startStageOfficialSyllabusPdf("", result.recommendedPortalUrl,
                                                selected, Collections.emptyList(), selected, null);
                                    });
                            return;
                        }
                        String serverFailReason = result != null ? result.failureReason : "";
                        String discStatus = result != null ? result.discoveryStatus : "";
                        String gateDetail = result != null
                                ? (!result.gateRejectReason.isEmpty() ? result.gateRejectReason : result.reason)
                                : "";
                        if (result != null && !result.availablePapers.isEmpty()) {
                            availableDiscoveryPapers.clear();
                            availableDiscoveryPapers.addAll(result.availablePapers);
                        }
                        if (result != null && !result.availableSubjects.isEmpty()) {
                            availableDiscoverySubjects.clear();
                            availableDiscoverySubjects.addAll(result.availableSubjects);
                        }
                        boolean needsSelection = "paper_selection_required".equals(discStatus)
                                || "subject_selection_required".equals(discStatus)
                                || "needs_paper".equalsIgnoreCase(serverFailReason)
                                || "needs_subject".equalsIgnoreCase(serverFailReason);
                        boolean isGateReject = needsSelection
                                || "doc_gate_rejected".equalsIgnoreCase(serverFailReason)
                                || "invalid_or_mismatched_document".equals(discStatus);
                        // R7/R8/R9: Consume typed Worker recoveryCandidates & deviceFetchUrls (supporting extensionless PDFs).
                        List<EveAdminModels.StagedSyllabusResult.RecoveryCandidate> typedCandidates =
                                result != null ? result.getRecoveryCandidates() : Collections.emptyList();
                        List<EveAdminModels.StagedSyllabusResult.RecoveryCandidate> eligibleTyped = new ArrayList<>();
                        for (EveAdminModels.StagedSyllabusResult.RecoveryCandidate rc : typedCandidates) {
                            if (rc != null && !rc.url.isEmpty() && EvePdfHelper.isAllowlistedOfficialUrl(rc.url)
                                    && rc.url.startsWith("https://")) {
                                eligibleTyped.add(rc);
                            }
                        }
                        if (!isGateReject && !hasPreFetchedPdf && eligibleTyped.size() >= 2
                                && EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(serverFailReason, 200)) {
                            stagingSyllabusBusy = false;
                            stagedInFlightKey = "";
                            stagedRecommendedPortalUrl = result != null ? result.recommendedPortalUrl : "";
                            stagedSyllabusStatusNote = "Multiple official documents found — choose one to verify.";
                            updateStagedPdfBarUi();
                            final List<String> labels = new ArrayList<>(eligibleTyped.size());
                            final java.util.Map<String, EveAdminModels.StagedSyllabusResult.RecoveryCandidate> byLabel =
                                    new java.util.LinkedHashMap<>();
                            for (EveAdminModels.StagedSyllabusResult.RecoveryCandidate rc : eligibleTyped) {
                                String titlePart = !rc.title.isEmpty() ? rc.title : rc.host;
                                String metaPart = !rc.scopeLabel.isEmpty() ? (rc.scopeLabel + " · " + rc.host) : rc.host;
                                String label = titlePart + " (" + metaPart + ")";
                                // Disambiguate identical titles with stable candidateId suffix.
                                if (byLabel.containsKey(label)) {
                                    String shortId = rc.candidateId.length() > 6 ? rc.candidateId.substring(0, 6) : rc.candidateId;
                                    label = label + " [" + shortId + "]";
                                }
                                labels.add(label);
                                byLabel.put(label, rc);
                            }
                            showRecycledChoicePickerDialog("Select Official Document", "Filter documents…",
                                    labels, "", chosen -> {
                                        if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                                        EveAdminModels.StagedSyllabusResult.RecoveryCandidate picked = byLabel.get(chosen);
                                        if (picked == null) return;
                                        final int nextSeq = ++stagedPdfSeq;
                                        final EveAdminExamEditorHelper.CallbackSnapshot pickSnap = captureCallbackSnapshot(nextSeq);
                                        stagingSyllabusBusy = true;
                                        updateStagedPdfBarUi();
                                        attemptDeviceIndiaIpSyllabusFallback(
                                                pickSnap,
                                                Collections.singletonList(picked.url),
                                                !picked.sourceListingUrl.isEmpty() ? picked.sourceListingUrl : webUrl,
                                                effectiveExamName,
                                                safeFileName,
                                                serverFailReason,
                                                identitySnapshot);
                                    });
                            return;
                        }
                        List<String> mergedFallbackPool = new ArrayList<>();
                        if (eligibleTyped.size() == 1) {
                            mergedFallbackPool.add(eligibleTyped.get(0).url);
                        }
                        if (result != null && !result.getDeviceFetchUrls().isEmpty()) {
                            for (String u : result.getDeviceFetchUrls()) {
                                if (u != null && !u.trim().isEmpty() && !mergedFallbackPool.contains(u.trim())) {
                                    mergedFallbackPool.add(u.trim());
                                }
                            }
                        }
                        for (String u : candidateUrls) {
                            if (u != null && !u.trim().isEmpty() && !mergedFallbackPool.contains(u.trim())) {
                                mergedFallbackPool.add(u.trim());
                            }
                        }
                        List<String> eligibleFallbackUrls = filterAllowlistedEligibleFallbackUrls(
                                mergedFallbackPool,
                                result != null && !result.getDeviceFetchUrls().isEmpty());
                        if (!isGateReject && !hasPreFetchedPdf && !eligibleFallbackUrls.isEmpty()
                                && EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(serverFailReason, 200)) {
                            attemptDeviceIndiaIpSyllabusFallback(stageSnap, eligibleFallbackUrls, webUrl, effectiveExamName, safeFileName, serverFailReason, identitySnapshot);
                            return;
                        }
                        stagingSyllabusBusy = false;
                        stagedInFlightKey = "";
                        stagedFailureReason = serverFailReason;
                        stagedDiscoveryStatus = discStatus;
                        if (result != null) {
                            stagedExamIdentityStatus = result.getExamIdentityStatus();
                            stagedDocumentStatus = result.getDocumentStatus();
                            stagedMetadataStatus = result.getMetadataStatus();
                            stagedActionableState = EveExamDiscoveryCoordinator.mapActionableState(
                                    200, result.getActionableState(), discStatus, serverFailReason,
                                    stagedDocumentStatus, stagedMetadataStatus);
                        }
                        stagedRecommendedPortalUrl = result != null ? result.recommendedPortalUrl : "";
                        stagedDocType = result != null ? result.docType : "";
                        stagedPage1Heading = result != null ? result.page1Heading : "";
                        stagedMirrorSourceUrl = result != null ? result.mirrorSourceUrl : "";
                        stagedGateRejectReason = isGateReject && !"device_capture_required".equals(discStatus) ? gateDetail : "";
                        if ("paper_selection_required".equals(discStatus) && !availableDiscoveryPapers.isEmpty()) {
                            lastMultiPaperLookupResult = null;
                            availablePaperCandidates.clear();
                            // The listing identifies the cycle to request, not a verified document.
                            // Bind the subsequent paper choice to that cycle so an older cached
                            // sibling paper cannot win after the selection.
                            if (result != null && selectedOfficialYear <= 0 && result.officialYear >= 1990) {
                                selectedOfficialYear = result.officialYear;
                            }
                        }
                        stagedSyllabusStatusNote = "device_capture_required".equals(discStatus) && result != null && !result.reason.isEmpty()
                                ? result.reason : !serverFailReason.isEmpty()
                                ? EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(serverFailReason, gateDetail)
                                : EveExamDiscoveryCoordinator.describeActionableState(stagedActionableState, gateDetail);
                        updateStagedPdfBarUi();
                        updateList();
                        if ("paper_selection_required".equals(discStatus) && result != null
                                && !result.availablePapers.isEmpty() && selectedPaper.isEmpty()
                                && !destroyed && getParentActivity() != null && fragmentView != null && fragmentView.isShown() && fragmentView.hasWindowFocus()) {
                            showDiscoveryPaperPicker();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                        String inferredReason = httpStatus == 413 ? "too_large"
                                : (httpStatus == 401 ? "auth_expired"
                                : (httpStatus == 403 ? "admin_forbidden"
                                : (httpStatus == 429 ? "rate_limit"
                                : (httpStatus == 400 ? "invalid_request"
                                : (httpStatus == 503 ? "ai_not_configured"
                                : (httpStatus == 404 ? "http_404" : ""))))));
                        // R18/EVE-P3-4A R3: Never interpret API HTTP 403/401/400/413/429/503 as a blocked portal.
                        List<String> eligibleErrUrls = filterAllowlistedEligibleFallbackUrls(candidateUrls);
                        if (!hasPreFetchedPdf && !eligibleErrUrls.isEmpty()
                                && EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback(inferredReason, httpStatus)) {
                            attemptDeviceIndiaIpSyllabusFallback(stageSnap, eligibleErrUrls, webUrl, effectiveExamName, safeFileName, inferredReason, identitySnapshot);
                            return;
                        }
                        stagingSyllabusBusy = false;
                        stagedInFlightKey = "";
                        stagedFailureReason = inferredReason;
                        stagedDiscoveryStatus = (httpStatus == 401 || httpStatus == 403)
                                ? "auth_or_permission_denied"
                                : "retryable_provider_failure";
                        stagedActionableState = EveExamDiscoveryCoordinator.mapActionableState(
                                httpStatus, "", stagedDiscoveryStatus, inferredReason, "", "");
                        stagedSyllabusStatusNote = EveExamDiscoveryCoordinator.describeActionableState(
                                stagedActionableState,
                                (httpStatus == 401 || httpStatus == 403 || httpStatus == 413 || httpStatus == 429) ? message : "");
                        updateStagedPdfBarUi();
                    }
                };
        if (hasPreFetchedPdf) {
            repo.runWithAdminToken(cb, token -> {
                EveAdminModels.StagedSyllabusResult res = repo.exams.stageOfficialSyllabusPdfMultipart(
                        token, preFetchedPdfBytes, safeFileName, sylUrl, effectiveCaptureMethod,
                        linkedConductingBoard, effectiveExamName,
                        identitySnapshot.officialYear, identitySnapshot.syllabusPageRange,
                        resolveEditModeExamId(), identitySnapshot);
                repo.postSuccess(cb, res);
            });
        } else {
            repo.runWithAdminToken(cb, token -> {
                EveAdminModels.StagedSyllabusResult res = repo.exams.stageOfficialSyllabusPdf(
                        token, sylUrl, webUrl, safeFileName, candidateUrls, effectiveExamName,
                        linkedConductingBoard, null, identitySnapshot);
                repo.postSuccess(cb, res);
            });
        }
        return true;
    }

    private void cancelAndClearActiveDeviceFallbackHandle() {
        EvePdfHelper.StreamReadHandle prev = activeDeviceFallbackHandle.getAndSet(null);
        if (prev != null) {
            prev.cancel();
        }
    }

    private void replaceActiveDeviceFallbackHandle(@NonNull EvePdfHelper.StreamReadHandle next) {
        EvePdfHelper.StreamReadHandle prev = activeDeviceFallbackHandle.getAndSet(next);
        if (prev != null && prev != next) {
            prev.cancel();
        }
    }

    private void clearActiveDeviceFallbackHandleIfMatches(@NonNull EvePdfHelper.StreamReadHandle expected) {
        activeDeviceFallbackHandle.compareAndSet(expected, null);
    }

    @NonNull
    private static List<String> filterAllowlistedEligibleFallbackUrls(@NonNull List<String> urls) {
        return filterAllowlistedEligibleFallbackUrls(urls, false);
    }

    @NonNull
    private static List<String> filterAllowlistedEligibleFallbackUrls(
            @NonNull List<String> urls,
            boolean allowExtensionlessServerCandidates) {
        List<String> upgraded = new ArrayList<>(urls.size());
        for (String u : urls) {
            if (u == null) continue;
            String up = EvePdfHelper.upgradeAllowlistedHttpToHttps(u.trim());
            if (!up.isEmpty()) upgraded.add(up);
        }
        List<String> nonDenied = EveExamDiscoveryCoordinator.filterEligibleFallbackUrls(upgraded);
        List<String> allowlisted = new ArrayList<>();
        for (String u : nonDenied) {
            if (EvePdfHelper.isAllowlistedOfficialUrl(u)
                    && (allowExtensionlessServerCandidates || EveExamDiscoveryCoordinator.isDirectDocumentUrl(u))) {
                allowlisted.add(u);
            }
        }
        return allowlisted;
    }

    private void attemptDeviceIndiaIpSyllabusFallback(
            @NonNull EveAdminExamEditorHelper.CallbackSnapshot stageSnap,
            @NonNull List<String> candidateUrls,
            @NonNull String webUrl,
            @NonNull String examName,
            @NonNull String safeFileName,
            @Nullable String serverFailureReason,
            @NonNull EveAdminModels.SyllabusIdentityRequest identitySnapshot) {
        if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
        if (stagedPdfStatusView != null) {
            stagedPdfStatusView.setText("Checking official portal from device...");
        }
        // R18: Route slow device-IP official portal download through dedicated bounded download lane
        // so Telegram's shared Utilities.globalQueue (draft persistence / SQLite cache) is never blocked.
        final EvePdfHelper.StreamReadHandle fallbackHandle = new EvePdfHelper.StreamReadHandle();
        replaceActiveDeviceFallbackHandle(fallbackHandle);
        repo.runDownloadTask(() -> {
            // R6: Strict direct-document fetch ONLY (NO HTML parsing or nested crawling on device).
            EvePdfHelper.ClientFetchedPdf fetched = EvePdfHelper.fetchDirectOfficialPdfFromDevice(
                    candidateUrls, EvePdfHelper.DEVICE_FETCH_TOTAL_BUDGET_MS, fallbackHandle);
            AndroidUtilities.runOnUIThread(() -> {
                clearActiveDeviceFallbackHandleIfMatches(fallbackHandle);
                if (fallbackHandle.isCancelled() || isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                if (fetched == null || !EvePdfHelper.validateOfficialPdfBytes(fetched.bytes).isEmpty()) {
                    stagingSyllabusBusy = false;
                    stagedInFlightKey = "";
                    stagedFailureReason = serverFailureReason != null ? serverFailureReason : "";
                    stagedDiscoveryStatus = "device_capture_required";
                    stagedSyllabusStatusNote = EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(stagedFailureReason);
                    updateStagedPdfBarUi();
                    return;
                }
                EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult> fallbackCb =
                        new EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult>() {
                            @Override
                            public void onSuccess(EveAdminModels.StagedSyllabusResult result) {
                                if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                                stagingSyllabusBusy = false;
                                if (result != null && result.staged && !result.syllabusUrl.isEmpty()) {
                                    pendingReviewResult = null;
                                    pendingReviewSnap = null;
                                    reopenReviewAfterPreview = false;
                                    applyStagedSyllabusSuccess(result, safeFileName, examName, fetched.finalUrl, "admin_upload");
                                    return;
                                } else if (result != null && result.isPendingReview() && result.getAvailableExams().isEmpty()) {
                                    // EVE-4B Batch 2.1 (R1): Strictly fail-closed — no automatic "Review Unverified PDF" popup.
                                    stagedInFlightKey = "";
                                    stagedFailureReason = result.failureReason;
                                    stagedDiscoveryStatus = "official_document_unavailable";
                                    stagedSyllabusStatusNote = !result.reason.isEmpty()
                                            ? result.reason
                                            : "Couldn't verify an official syllabus for this exam. Open Official Site · Pick PDF · Retry.";
                                    updateStagedPdfBarUi();
                                    return;
                                } else {
                                    stagedInFlightKey = "";
                                    String failCode = result != null ? result.failureReason : "";
                                    String gateDetail = result != null
                                            ? (!result.gateRejectReason.isEmpty() ? result.gateRejectReason : result.reason)
                                            : "";
                                    stagedFailureReason = failCode;
                                    stagedDiscoveryStatus = result != null ? result.discoveryStatus : "invalid_or_mismatched_document";
                                    stagedDocType = result != null ? result.docType : "";
                                    stagedPage1Heading = result != null ? result.page1Heading : "";
                                    stagedMirrorSourceUrl = result != null ? result.mirrorSourceUrl : "";
                                    stagedGateRejectReason = ("doc_gate_rejected".equalsIgnoreCase(failCode)
                                            || "needs_subject".equalsIgnoreCase(failCode)
                                            || "needs_paper".equalsIgnoreCase(failCode)) ? gateDetail : "";
                                    stagedSyllabusStatusNote = !failCode.isEmpty()
                                            ? EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(failCode, gateDetail)
                                            : (!gateDetail.isEmpty()
                                                    ? gateDetail
                                                    : "Official PDF fetched on device, but vault staging failed.");
                                }
                                updateStagedPdfBarUi();
                                updateList();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
                                stagingSyllabusBusy = false;
                                stagedInFlightKey = "";
                                stagedDiscoveryStatus = httpStatus == 429 ? "retryable_provider_failure" : "retryable_provider_failure";
                                stagedActionableState = EveExamDiscoveryCoordinator.mapActionableState(
                                        httpStatus, "", stagedDiscoveryStatus, "", "", "");
                                stagedSyllabusStatusNote = httpStatus == 413
                                        ? EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("too_large")
                                        : EveExamDiscoveryCoordinator.describeActionableState(stagedActionableState, message);
                                updateStagedPdfBarUi();
                            }
                        };
                repo.runWithAdminToken(fallbackCb, token -> {
                    EveAdminModels.StagedSyllabusResult res = repo.exams.stageOfficialSyllabusPdfMultipart(
                            token, fetched.bytes, safeFileName, fetched.finalUrl, "admin_upload",
                            linkedConductingBoard, examName,
                            identitySnapshot.officialYear, identitySnapshot.syllabusPageRange,
                            resolveEditModeExamId(), identitySnapshot);
                    repo.postSuccess(fallbackCb, res);
                });
            });
        }, () -> {
            if (isCallbackSnapshotStale(stageSnap, stagedPdfSeq)) return;
            stagingSyllabusBusy = false;
            stagedInFlightKey = "";
            stagedDiscoveryStatus = "retryable_provider_failure";
            stagedSyllabusStatusNote = "Download queue is busy — please retry in a moment.";
            updateStagedPdfBarUi();
        });
    }

    private void runSyllabusRecheck() {
        if (destroyed || recheckSyllabusBusy || existing == null || existing.id.trim().isEmpty()) {
            return;
        }
        recheckSyllabusBusy = true;
        if (stagedPdfBar != null) {
            stagedPdfBar.setVisibility(View.VISIBLE);
        }
        if (stagedPdfSpinner != null) {
            stagedPdfSpinner.setVisibility(View.VISIBLE);
        }
        if (stagedPdfStatusView != null) {
            stagedPdfStatusView.setText("Re-checking attached syllabus PDF...");
        }
        final String targetExamId = existing.id.trim();
        EveAdminRepository.ResultCallback<EveAdminModels.SyllabusRecheckResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.SyllabusRecheckResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.SyllabusRecheckResult result) {
                        if (destroyed) return;
                        recheckSyllabusBusy = false;
                        if (result != null && result.revoked) {
                            discardStagedSyllabusPdf(true);
                            initialSyllabusFileName = "";
                            initialSyllabusUrl = "";
                            clearPendingSyllabus = true;
                            if (syllabusOutlineInput != null) {
                                syllabusOutlineInput.setText("");
                            }
                            stagedFailureReason = "doc_gate_rejected";
                            stagedGateRejectReason = result.reason;
                            stagedDocType = result.docType;
                            stagedPage1Heading = result.page1Heading;
                            stagedSyllabusStatusNote = !result.reason.isEmpty()
                                    ? result.reason
                                    : "Attached PDF was revoked by the verification gate.";
                            updateStagedPdfBarUi();
                            updateList();
                            if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(
                                        stagedSyllabusStatusNote).show();
                            }
                            return;
                        }
                        if (result != null && !result.rechecked) {
                            stagedSyllabusStatusNote = result.reason.isEmpty() ? "Re-check inconclusive; original attachment preserved." : result.reason;
                            updateStagedPdfBarUi();
                            return;
                        }
                        if (result != null) {
                            stagedDocType = result.docType;
                            stagedPage1Heading = result.page1Heading;
                            stagedGateRejectReason = "";
                        }
                        updateStagedPdfBarUi();
                        updateList();
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            String label = result != null && !result.docType.isEmpty()
                                    ? EveAdminExamEditorHelper.formatDocTypeLabel(result.docType)
                                    : "Syllabus";
                            BulletinFactory.of(EveAdminExamEditorFragment.this).createSimpleBulletin(
                                    R.raw.contact_check,
                                    "Re-check passed (" + label + ")").show();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        recheckSyllabusBusy = false;
                        updateStagedPdfBarUi();
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(
                                    message != null && !message.trim().isEmpty()
                                            ? message
                                            : "Could not re-check attached syllabus PDF.").show();
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.SyllabusRecheckResult res = repo.exams.recheckAttachedSyllabus(token, targetExamId);
            repo.postSuccess(cb, res);
        });
    }

    private void updateStagedPdfBarUi() {
        if (stagedPdfBar == null || stagedPdfStatusView == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        if (stagingSyllabusBusy || recheckSyllabusBusy) {
            stagedPdfBar.setVisibility(View.VISIBLE);
            if (stagedPdfSpinner != null) stagedPdfSpinner.setVisibility(View.VISIBLE);
            if (stagedPdfCheckIcon != null) stagedPdfCheckIcon.setVisibility(View.GONE);
            if (stagedPdfViewBtn != null) stagedPdfViewBtn.setVisibility(View.GONE);
            if (stagedPdfRemoveBtn != null) stagedPdfRemoveBtn.setVisibility(View.GONE);
            if (stagedPdfActionRow != null) stagedPdfActionRow.setVisibility(View.GONE);
            stagedPdfStatusView.setText(recheckSyllabusBusy
                    ? "Re-checking attached syllabus PDF..."
                    : "Fetching official syllabus PDF...");
            stagedPdfStatusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            stagedPdfBar.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.10f)));
            return;
        }
        if (!stagedSyllabusUrl.isEmpty()) {
            stagedPdfBar.setVisibility(View.VISIBLE);
            if (stagedPdfSpinner != null) stagedPdfSpinner.setVisibility(View.GONE);
            if (stagedPdfCheckIcon != null) {
                EveAdminExamEditorHelper.VerificationBadgeVisual badgeVis =
                        EveAdminExamEditorHelper.resolveVerificationBadgeVisual(
                                stagedVerificationStatus, stagedCaptureMethod, stagedMirrorSourceUrl);
                int iconColorKey = badgeVis == EveAdminExamEditorHelper.VerificationBadgeVisual.VERIFIED_GREEN
                        ? Theme.key_windowBackgroundWhiteGreenText
                        : (badgeVis == EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE
                                ? Theme.key_windowBackgroundWhiteBlueText
                                : Theme.key_text_RedBold);
                stagedPdfCheckIcon.setImageResource(R.drawable.msg_select);
                stagedPdfCheckIcon.setColorFilter(Theme.getColor(iconColorKey, rp));
                stagedPdfCheckIcon.setVisibility(View.VISIBLE);
            }
            if (stagedPdfViewBtn != null) {
                stagedPdfViewBtn.setVisibility(View.VISIBLE);
                stagedPdfViewBtn.setText(viewingStagedPdf ? "Opening..." : "View");
                stagedPdfViewBtn.setOnClickListener(v -> openStagedSyllabusInViewer());
            }
            if (stagedPdfRemoveBtn != null) stagedPdfRemoveBtn.setVisibility(View.VISIBLE);
            boolean showChangePaper = !availableDiscoveryPapers.isEmpty();
            boolean showChangeSubject = !availableDiscoverySubjects.isEmpty();
            if (stagedPdfChangePaperBtn != null) {
                stagedPdfChangePaperBtn.setVisibility(showChangePaper ? View.VISIBLE : View.GONE);
            }
            if (stagedPdfChangeSubjectBtn != null) {
                stagedPdfChangeSubjectBtn.setVisibility(showChangeSubject ? View.VISIBLE : View.GONE);
            }
            if (stagedPdfActionRow != null) {
                stagedPdfActionRow.setVisibility((showChangePaper || showChangeSubject) ? View.VISIBLE : View.GONE);
            }
            String sizeLabel = stagedSyllabusSizeBytes > 0L
                    ? (" (" + EvePdfHelper.formatPdfFileSize(stagedSyllabusSizeBytes) + ")")
                    : "";
            String badgeLabel = EveAdminExamEditorHelper.formatVerificationBadgeLabel(
                    stagedVerificationStatus, stagedCaptureMethod, stagedMirrorSourceUrl);
            String pageRangeSuffix = !stagedSyllabusPageRange.isEmpty()
                    ? (" \u2022 " + stagedSyllabusPageRange)
                    : "";
            String docTypeSuffix = !stagedDocType.isEmpty()
                    ? (" \u2022 " + EveAdminExamEditorHelper.formatDocTypeLabel(stagedDocType))
                    : "";
            String headingSuffix = !stagedPage1Heading.isEmpty()
                    ? ("\n" + stagedPage1Heading)
                    : "";
            // R0a: Always render status notes & credential conflicts even when a PDF is attached or restored from draft.
            String reviewSuffix = "";
            if (!stagedSyllabusStatusNote.isEmpty()) {
                reviewSuffix = "\n\u26A0 " + stagedSyllabusStatusNote;
            } else if (!stagedCredentialConflicts.isEmpty()) {
                reviewSuffix = "\n\u26A0 Review PDF credentials: " + stagedCredentialConflicts.get(0)
                        + (stagedCredentialConflicts.size() > 1 ? " (+" + (stagedCredentialConflicts.size() - 1) + " more)" : "");
            }
            stagedPdfStatusView.setText(badgeLabel + ": " + stagedSyllabusFileName + sizeLabel + pageRangeSuffix + docTypeSuffix + headingSuffix + reviewSuffix);
            stagedPdfStatusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            boolean authVerified = EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                    true, stagedVerificationStatus, stagedCaptureMethod, stagedMirrorSourceUrl, "");
            boolean hasConflicts = !stagedCredentialConflicts.isEmpty() || !stagedSyllabusStatusNote.isEmpty();
            int bgKey = hasConflicts
                    ? Theme.key_color_orange
                    : (authVerified
                            ? Theme.key_windowBackgroundWhiteGreenText
                            : Theme.key_text_RedBold);
            stagedPdfBar.setBackground(Theme.createRoundRectDrawable(
                    dp(10), Theme.multAlpha(Theme.getColor(bgKey, rp), 0.12f)));
            return;
        }
        if (stagedPdfActionRow != null) {
            boolean showRecoveryPaper = !availableDiscoveryPapers.isEmpty();
            boolean showRecoverySubject = !availableDiscoverySubjects.isEmpty();
            if (stagedPdfChangePaperBtn != null) {
                stagedPdfChangePaperBtn.setVisibility(showRecoveryPaper ? View.VISIBLE : View.GONE);
            }
            if (stagedPdfChangeSubjectBtn != null) {
                stagedPdfChangeSubjectBtn.setVisibility(showRecoverySubject ? View.VISIBLE : View.GONE);
            }
            stagedPdfActionRow.setVisibility((showRecoveryPaper || showRecoverySubject) && !stagedSyllabusStatusNote.isEmpty()
                    ? View.VISIBLE : View.GONE);
        }
        if (!stagedSyllabusStatusNote.isEmpty()) {
            stagedPdfBar.setVisibility(View.VISIBLE);
            if (stagedPdfSpinner != null) stagedPdfSpinner.setVisibility(View.GONE);
            if (stagedPdfCheckIcon != null) stagedPdfCheckIcon.setVisibility(View.GONE);
            boolean needsPaper = "paper_selection_required".equals(stagedDiscoveryStatus) && !availableDiscoveryPapers.isEmpty();
            boolean needsSubject = "subject_selection_required".equals(stagedDiscoveryStatus) && !availableDiscoverySubjects.isEmpty();
            boolean canRetry = "retryable_provider_failure".equals(stagedDiscoveryStatus)
                    || "portal_temporarily_inaccessible".equals(stagedDiscoveryStatus);
            if (stagedPdfViewBtn != null) {
                if (needsPaper || needsSubject) {
                    stagedPdfViewBtn.setVisibility(View.VISIBLE);
                    stagedPdfViewBtn.setText(LocaleController.getString(R.string.EveSyllabusSelect));
                    stagedPdfViewBtn.setOnClickListener(v -> {
                        if (needsPaper) showDiscoveryPaperPicker();
                        else showDiscoverySubjectPicker();
                    });
                } else if (canRetry) {
                    stagedPdfViewBtn.setVisibility(View.VISIBLE);
                    stagedPdfViewBtn.setText(LocaleController.getString(R.string.EveSyllabusRetry));
                    stagedPdfViewBtn.setOnClickListener(v -> {
                        String effName = currentTargetExamName();
                        String retryWebsiteUrl = !stagedRecommendedPortalUrl.isEmpty()
                                ? stagedRecommendedPortalUrl
                                : resolveInAppPortal(effName);
                        startStageOfficialSyllabusPdf(stagedOfficialSyllabusUrl, retryWebsiteUrl, effName, new ArrayList<>(stagedSourceUrls), effName, null);
                    });
                } else if (!resolveInAppPortal(currentTargetExamName()).isEmpty()
                        && !"unauthorized".equals(stagedFailureReason) && !"forbidden".equals(stagedFailureReason)
                        && !"admin_forbidden".equals(stagedFailureReason) && !"auth_expired".equals(stagedFailureReason)) {
                    stagedPdfViewBtn.setVisibility(View.VISIBLE);
                    stagedPdfViewBtn.setText("Open here");
                    stagedPdfViewBtn.setOnClickListener(v -> launchOfficialPortalWebView());
                } else {
                    stagedPdfViewBtn.setVisibility(View.GONE);
                }
            }
            if (stagedPdfRemoveBtn != null) stagedPdfRemoveBtn.setVisibility(View.GONE);
            String displayNote = !stagedGateRejectReason.isEmpty() ? stagedGateRejectReason : stagedSyllabusStatusNote;
            if (!stagedDocType.isEmpty() && !displayNote.toLowerCase(java.util.Locale.US).contains(stagedDocType.replace('_', ' '))) {
                displayNote = EveAdminExamEditorHelper.formatDocTypeLabel(stagedDocType) + ": " + displayNote;
            }
            stagedPdfStatusView.setText(displayNote);
            boolean isHardError = !stagedGateRejectReason.isEmpty() && !needsPaper && !needsSubject;
            stagedPdfStatusView.setTextColor(Theme.getColor(
                    isHardError
                            ? Theme.key_text_RedRegular
                            : ((needsPaper || needsSubject || canRetry)
                                    ? Theme.key_windowBackgroundWhiteBlackText
                                    : Theme.key_windowBackgroundWhiteGrayText2),
                    rp));
            stagedPdfBar.setBackground(Theme.createRoundRectDrawable(
                    dp(10),
                    isHardError
                            ? Theme.multAlpha(Theme.getColor(Theme.key_text_RedRegular, rp), 0.10f)
                            : ((needsPaper || needsSubject || canRetry)
                                    ? Theme.multAlpha(Theme.getColor(Theme.key_color_orange, rp), 0.12f)
                                    : Theme.getColor(Theme.key_windowBackgroundGray, rp))));
            return;
        }
        stagedPdfBar.setVisibility(View.GONE);
    }

    private void openPendingOcrReview(@NonNull EveAdminExamEditorHelper.CallbackSnapshot snap,
                                      @NonNull EveAdminModels.StagedSyllabusResult result) {
        if (isCallbackSnapshotStale(snap, stagedPdfSeq) || getParentActivity() == null) return;
        final Activity act = getParentActivity();
        final String reviewToken = result.getReviewToken();
        final boolean canConfirmAttach = !result.isReadabilityReviewOnly()
                && !reviewToken.isEmpty()
                && !result.syllabusUrl.isEmpty()
                && result.sha256.length() == 64;
        // EVE-4B Batch 2.1 (R1): Do not surface automatic "Review Unverified PDF" modal popups.
        if (canConfirmAttach) {
            pendingReviewResult = null;
            pendingReviewSnap = null;
            reopenReviewAfterPreview = false;
            stagedDiscoveryStatus = "official_document_unavailable";
            stagedSyllabusStatusNote = !result.reason.isEmpty()
                    ? result.reason
                    : "Couldn't verify an official syllabus for this exam. Open Official Site · Pick PDF · Retry.";
            updateStagedPdfBarUi();
            return;
        }
        // Readability review only (scanned / unreadable PDFs stay strictly view-only).
        if (!result.syllabusUrl.isEmpty() && result.sha256.length() == 64) {
            previewPendingReviewPdf(snap, result);
            return;
        }
        if (!EvePdfHelper.isAllowlistedOfficialUrl(result.sourceUrl) || result.sha256.length() != 64) {
            stagedSyllabusStatusNote = !result.reason.isEmpty()
                    ? result.reason
                    : "Review PDF unavailable. Download and attach manually if needed.";
            updateStagedPdfBarUi();
            return;
        }
        final Context app = act.getApplicationContext();
        final String sha = result.sha256;
        final String url = result.sourceUrl;
        final String scopeName = currentTargetExamName();
        final EvePdfHelper.StreamReadHandle handle = new EvePdfHelper.StreamReadHandle();
        replaceActiveDeviceFallbackHandle(handle);
        repo.runDownloadTask(() -> {
            java.io.File pending = null;
            try {
                // R8: Strict direct-document fetch only (never run automatic HTML crawler on device).
                EvePdfHelper.ClientFetchedPdf fetched = EvePdfHelper.fetchDirectOfficialPdfFromDevice(
                        Collections.singletonList(url), EvePdfHelper.DEVICE_FETCH_TOTAL_BUDGET_MS, handle);
                if (fetched == null || !url.equals(fetched.finalUrl) || !sha.equalsIgnoreCase(EvePdfHelper.sha256Hex(fetched.bytes))) {
                    throw new java.io.IOException("PDF identity changed.");
                }
                pending = java.io.File.createTempFile("eve_review_", ".pdf", app.getCacheDir());
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(pending)) {
                    out.write(fetched.bytes);
                }
                if (!EvePdfHelper.matchesFileSha256(pending, sha)) throw new java.io.IOException("Digest mismatch.");
                final java.io.File file = pending;
                AndroidUtilities.runOnUIThread(() -> {
                    clearActiveDeviceFallbackHandleIfMatches(handle);
                    if (handle.isCancelled() || isCallbackSnapshotStale(snap, stagedPdfSeq)) {
                        EvePdfHelper.runOnPdfIoExecutor(() -> file.delete());
                        return;
                    }
                    presentFragment(org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.forAdminReviewFile(
                            file, scopeName + " — review only", sha, true, url));
                });
            } catch (Exception e) {
                if (pending != null) pending.delete();
                AndroidUtilities.runOnUIThread(() -> {
                    clearActiveDeviceFallbackHandleIfMatches(handle);
                    if (isCallbackSnapshotStale(snap, stagedPdfSeq)) return;
                    stagedSyllabusStatusNote = "Review PDF unavailable or changed. Retry official discovery.";
                    updateStagedPdfBarUi();
                });
            }
        }, () -> AndroidUtilities.runOnUIThread(() -> {
            clearActiveDeviceFallbackHandleIfMatches(handle);
            if (isCallbackSnapshotStale(snap, stagedPdfSeq)) return;
            stagedSyllabusStatusNote = "PDF review queue busy. Retry discovery.";
            updateStagedPdfBarUi();
        }));
    }

    private void previewPendingReviewPdf(@NonNull EveAdminExamEditorHelper.CallbackSnapshot snap,
                                         @NonNull EveAdminModels.StagedSyllabusResult result) {
        final Context ctx = getParentActivity();
        if (ctx == null || isCallbackSnapshotStale(snap, stagedPdfSeq) || result.syllabusUrl.isEmpty()) return;
        final String targetUrl = result.syllabusUrl;
        final String targetName = !result.syllabusFileName.isEmpty() ? result.syllabusFileName : "review-syllabus.pdf";
        final String expectedSha = result.sha256;
        final String ownerScope = boundOwnerUid + ":" + boundAccount;
        viewingStagedPdf = true;
        updateStagedPdfBarUi();
        EveAdminRepository.ResultCallback<java.io.File> cb = new EveAdminRepository.ResultCallback<java.io.File>() {
            @Override
            public void onSuccess(java.io.File pdfFile) {
                if (isCallbackSnapshotStale(snap, stagedPdfSeq)) return;
                viewingStagedPdf = false;
                updateStagedPdfBarUi();
                if (pdfFile != null && pdfFile.exists()) {
                    if (!result.isReadabilityReviewOnly() && !result.getReviewToken().isEmpty()) {
                        pendingReviewResult = result;
                        pendingReviewSnap = snap;
                        reopenReviewAfterPreview = true;
                    }
                    presentFragment(org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.forAdminReviewFile(
                            pdfFile, targetName + " (Review)", expectedSha, false, result.sourceUrl));
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (isCallbackSnapshotStale(snap, stagedPdfSeq)) return;
                viewingStagedPdf = false;
                stagedSyllabusStatusNote = !TextUtils.isEmpty(message) ? message : "Unable to preview review PDF.";
                updateStagedPdfBarUi();
                if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                    BulletinFactory.of(EveAdminExamEditorFragment.this)
                            .createErrorBulletin(stagedSyllabusStatusNote)
                            .show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            try {
                java.io.File f = repo.exams.downloadStagedSyllabusToCache(ctx, token, targetUrl, targetName, expectedSha, ownerScope);
                repo.postSuccess(cb, f);
            } catch (Exception e) {
                repo.postError(cb, e.getMessage() != null ? e.getMessage() : "Review PDF download failed.", 0);
            }
        });
    }

    private void confirmPendingReviewAttach(@NonNull EveAdminExamEditorHelper.CallbackSnapshot snap,
                                            @NonNull EveAdminModels.StagedSyllabusResult pending) {
        if (destroyed || isCallbackSnapshotStale(snap, stagedPdfSeq) || pending.getReviewToken().isEmpty()) return;
        final String effName = currentTargetExamName();
        final String safeName = !pending.syllabusFileName.isEmpty()
                ? pending.syllabusFileName
                : EvePdfHelper.buildReadableExamSyllabusFileName(effName);
        final String examId = resolveEditModeExamId();
        final EveAdminModels.SyllabusIdentityRequest idSnap = buildCurrentIdentityRequest();
        stagingSyllabusBusy = true;
        stagedSyllabusStatusNote = "Confirming unverified attachment...";
        updateStagedPdfBarUi();
        EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.StagedSyllabusResult confirmed) {
                        if (isCallbackSnapshotStale(snap, stagedPdfSeq)) return;
                        if (confirmed != null && confirmed.staged && !confirmed.syllabusUrl.isEmpty()) {
                            pendingReviewResult = null;
                            pendingReviewSnap = null;
                            reopenReviewAfterPreview = false;
                            applyStagedSyllabusSuccess(confirmed, safeName, effName, pending.sourceUrl, pending.captureMethod);
                            return;
                        }
                        stagingSyllabusBusy = false;
                        stagedInFlightKey = "";
                        stagedSyllabusStatusNote = (confirmed != null && !confirmed.reason.isEmpty())
                                ? confirmed.reason
                                : "Could not attach reviewed document. Rediscover and retry.";
                        updateStagedPdfBarUi();
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            BulletinFactory.of(EveAdminExamEditorFragment.this)
                                    .createErrorBulletin(stagedSyllabusStatusNote)
                                    .show();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (isCallbackSnapshotStale(snap, stagedPdfSeq)) return;
                        stagingSyllabusBusy = false;
                        stagedInFlightKey = "";
                        stagedSyllabusStatusNote = !TextUtils.isEmpty(message)
                                ? message
                                : "Review confirmation failed. Rediscover and retry.";
                        updateStagedPdfBarUi();
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            BulletinFactory.of(EveAdminExamEditorFragment.this)
                                    .createErrorBulletin(stagedSyllabusStatusNote)
                                    .show();
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.StagedSyllabusResult res = repo.exams.confirmReviewedSyllabusPdf(
                    token,
                    pending.getReviewToken(),
                    pending.getReviewOpId(),
                    pending.sourceUrl,
                    pending.getSourceKind(),
                    effName,
                    linkedConductingBoard,
                    examId,
                    idSnap);
            repo.postSuccess(cb, res);
        });
    }

    private void openStagedSyllabusInViewer() {
        if (destroyed || viewingStagedPdf || stagedSyllabusUrl.isEmpty()) return;
        if (cachedStagedPdfFile != null && cachedStagedPdfFile.exists() && cachedStagedPdfFile.length() > 0L) {
            presentFragment(org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.forAdminReviewFile(
                    cachedStagedPdfFile, stagedSyllabusFileName, stagedSyllabusSha256, false));
            return;
        }
        final Context ctx = getParentActivity();
        if (ctx == null) return;
        final int seq = stagedPdfSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot viewSnap = captureCallbackSnapshot(seq);
        final String targetUrl = stagedSyllabusUrl;
        final String targetName = stagedSyllabusFileName;
        final String expectedSha = stagedSyllabusSha256;
        final String ownerScope = boundOwnerUid + ":" + boundAccount;
        viewingStagedPdf = true;
        updateStagedPdfBarUi();
        EveAdminRepository.ResultCallback<java.io.File> cb = new EveAdminRepository.ResultCallback<java.io.File>() {
            @Override
            public void onSuccess(java.io.File pdfFile) {
                if (isCallbackSnapshotStale(viewSnap, stagedPdfSeq)) return;
                viewingStagedPdf = false;
                cachedStagedPdfFile = pdfFile;
                updateStagedPdfBarUi();
                if (pdfFile != null && pdfFile.exists()) {
                    presentFragment(org.telegram.ui.eve.exams.EveInAppPdfViewerFragment.forAdminReviewFile(
                            pdfFile, targetName, expectedSha, false));
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (isCallbackSnapshotStale(viewSnap, stagedPdfSeq)) return;
                viewingStagedPdf = false;
                updateStagedPdfBarUi();
                if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                    BulletinFactory.of(EveAdminExamEditorFragment.this)
                            .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Unable to open staged PDF.")
                            .show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            try {
                java.io.File f = repo.exams.downloadStagedSyllabusToCache(ctx, token, targetUrl, targetName, expectedSha, ownerScope);
                repo.postSuccess(cb, f);
            } catch (Exception e) {
                repo.postError(cb, e.getMessage() != null ? e.getMessage() : "PDF download failed.", 0);
            }
        });
    }

    private void buildRulesCard(Context context, Theme.ResourcesProvider rp) {
        rulesCard = new LinearLayout(context);
        rulesCard.setOrientation(LinearLayout.VERTICAL);
        rulesCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        minutesOutline = new OutlineTextContainerView(context, rp);
        minutesOutline.setText("Time Limit (minutes, 1\u2013600)");
        minutesInput = createOutlinedEditText(
                context, minutesOutline, initialMinutes, "60", InputType.TYPE_CLASS_NUMBER, rp);
        baseTimeLimitMinutes = parseBoundedPositive(initialMinutes, 60);
        int parsedInitExtra = parseBoundedPositive(initialExtraMinE, 0);
        omrExtraMinutesValue = parsedInitExtra > 0 ? Math.min(60, parsedInitExtra) : 10;
        if (omrFifthOptionEnabled && parsedInitExtra > 0) {
            baseTimeLimitMinutes = EveAdminExamEditorHelper.computeBaseTimeLimit(
                    baseTimeLimitMinutes, omrExtraMinutesValue, true);
        }
        minutesInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("minutes", "manual");
            }
            if (!suppressTimeSync) {
                int typed = parseBoundedPositive(textOr(minutesInput, ""), 0);
                if (typed > 0) {
                    baseTimeLimitMinutes = EveAdminExamEditorHelper.computeBaseTimeLimit(
                            typed, omrExtraMinutesValue, omrFifthOptionEnabled);
                }
                updateOmrTimeBreakdownUi();
            }
            setFieldError(minutesOutline, minutesErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        rulesCard.addView(minutesOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));
        minutesErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(minutesErrorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 8));

        countOutline = new OutlineTextContainerView(context, rp);
        countOutline.setText("Total Questions (1\u2013500)");
        countInput = createOutlinedEditText(
                context, countOutline, initialCount, "150", InputType.TYPE_CLASS_NUMBER, rp);
        countInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("count", "manual");
            }
            setFieldError(countOutline, countErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        rulesCard.addView(countOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));
        countErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(countErrorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 8));

        totalMarksOutline = new OutlineTextContainerView(context, rp);
        totalMarksOutline.setText("Total Marks (exact rational marks/Q)");
        totalMarksInput = createOutlinedEditText(
                context, totalMarksOutline, initialTotalMarks, "200",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, rp);
        totalMarksInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("totalMarks", "manual");
            }
            setFieldError(totalMarksOutline, totalMarksErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        rulesCard.addView(totalMarksOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));
        totalMarksErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(totalMarksErrorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 10));

        negLabelView = new TextView(context);
        negLabelView.setText("Wrong Answer Negative Ratio");
        negLabelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        negLabelView.setTypeface(AndroidUtilities.bold());
        rulesCard.addView(negLabelView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 0, 0, 6));

        HorizontalScrollView negScroll = new HorizontalScrollView(context);
        negScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(context);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < NEG_PRESETS.length; i++) {
            final String preset = NEG_PRESETS[i];
            TextView chip = createChipView(context, preset);
            chip.setOnClickListener(v -> {
                if ("Custom".equals(preset)) {
                    negativeMarkUnresolved = false;
                    customNegVisible = true;
                    customNegOutline.setVisibility(View.VISIBLE);
                    customNegInput.requestFocus();
                } else {
                    negativeMarkUnresolved = false;
                    customNegVisible = false;
                    if (customNegInput != null) customNegInput.setText("");
                    customNegOutline.setVisibility(View.GONE);
                    selectedNeg = preset;
                }
                markFieldOwner("neg", "manual");
                setFieldError(customNegOutline, negErrorView, "");
                updateNegChipStyles(rp);
                refreshLiveSummary();
                persistDraftSafely();
            });
            negChipViews[i] = chip;
            chipsRow.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, i == NEG_PRESETS.length - 1 ? 0 : 6, 0));
        }
        negScroll.addView(chipsRow);
        rulesCard.addView(negScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        customNegOutline = new OutlineTextContainerView(context, rp);
        customNegOutline.setText("Custom Wrong Ratio (e.g. 1/3 or 0.25)");
        customNegInput = createOutlinedEditText(
                context, customNegOutline, customNegVisible ? initialNeg : "", "e.g. 1/3 or 0.25",
                InputType.TYPE_CLASS_TEXT, rp);
        customNegInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("neg", "manual");
            }
            setFieldError(customNegOutline, negErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        customNegOutline.setVisibility(customNegVisible ? View.VISIBLE : View.GONE);
        rulesCard.addView(customNegOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));

        negErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(negErrorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 10));

        // OMR 5th Option Toggle & Controls
        omrToggleTitleView = new TextView(context);
        omrToggleTitleView.setText("OMR 5th Option Rule (Option E: Question Not Attempted)");
        omrToggleTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        omrToggleTitleView.setTypeface(AndroidUtilities.bold());
        rulesCard.addView(omrToggleTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 4, 0, 2));

        omrToggleCell = new org.telegram.ui.Cells.TextCheckCell(context, rp);
        omrToggleCell.setTextAndCheck("Enable Option E (OMR 5th Option)", omrFifthOptionEnabled, false);
        omrToggleCell.setOnClickListener(v -> {
            toggleOptionE(!omrFifthOptionEnabled);
        });
        rulesCard.addView(omrToggleCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, -8, 0, -8, 2));

        omrTimeBreakdownView = new TextView(context);
        omrTimeBreakdownView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        omrTimeBreakdownView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        omrTimeBreakdownView.setVisibility(View.GONE);
        rulesCard.addView(omrTimeBreakdownView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 6));
        updateOmrTimeBreakdownUi();

        omrContainer = new LinearLayout(context);
        omrContainer.setOrientation(LinearLayout.VERTICAL);
        omrContainer.setVisibility(omrFifthOptionEnabled ? View.VISIBLE : View.GONE);

        blankLabelView = new TextView(context);
        blankLabelView.setText("Completely Blank (Unmarked) Penalty Ratio");
        blankLabelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        blankLabelView.setTypeface(AndroidUtilities.bold());
        omrContainer.addView(blankLabelView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 4, 0, 6));

        HorizontalScrollView blankScroll = new HorizontalScrollView(context);
        blankScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout blankRow = new LinearLayout(context);
        blankRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < BLANK_PRESETS.length; i++) {
            final String preset = BLANK_PRESETS[i];
            TextView chip = createChipView(context, preset);
            chip.setOnClickListener(v -> {
                if ("Custom".equals(preset)) {
                    customBlankVisible = true;
                    customBlankOutline.setVisibility(View.VISIBLE);
                    customBlankInput.requestFocus();
                } else {
                    customBlankVisible = false;
                    customBlankOutline.setVisibility(View.GONE);
                    selectedBlank = preset;
                }
                markFieldOwner("blank", "manual");
                setFieldError(null, omrErrorView, "");
                updateBlankChipStyles(rp);
                refreshLiveSummary();
                persistDraftSafely();
            });
            blankChipViews[i] = chip;
            blankRow.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, i == BLANK_PRESETS.length - 1 ? 0 : 6, 0));
        }
        blankScroll.addView(blankRow);
        omrContainer.addView(blankScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        customBlankOutline = new OutlineTextContainerView(context, rp);
        customBlankOutline.setText("Custom Blank Penalty Ratio (e.g. 1/3)");
        customBlankInput = createOutlinedEditText(
                context, customBlankOutline, customBlankVisible ? initialBlank : "", "e.g. 1/3",
                InputType.TYPE_CLASS_TEXT, rp);
        customBlankInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("blank", "manual");
            }
            setFieldError(customBlankOutline, omrErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        customBlankOutline.setVisibility(customBlankVisible ? View.VISIBLE : View.GONE);
        omrContainer.addView(customBlankOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        disqualifyPctOutline = new OutlineTextContainerView(context, rp);
        disqualifyPctOutline.setText("Disqualify if Completely Blank > % (default 10)");
        disqualifyPctInput = createOutlinedEditText(
                context, disqualifyPctOutline, initialDisqualifyPct, "10",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, rp);
        disqualifyPctInput.addTextChangedListener(clearErrorWatcher(() -> {
            setFieldError(disqualifyPctOutline, omrErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        omrContainer.addView(disqualifyPctOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        extraMinutesOutline = new OutlineTextContainerView(context, rp);
        extraMinutesOutline.setText("Extra Time for Option E (minutes, 0\u201360)");
        extraMinutesInput = createOutlinedEditText(
                context, extraMinutesOutline, initialExtraMinE, "10", InputType.TYPE_CLASS_NUMBER, rp);
        extraMinutesInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressTimeSync) {
                int parsed = parseBoundedPositive(textOr(extraMinutesInput, ""), -1);
                if (parsed >= 0) {
                    omrExtraMinutesValue = Math.min(60, parsed);
                }
                if (omrFifthOptionEnabled) {
                    syncMinutesInputFromBase();
                } else {
                    updateOmrTimeBreakdownUi();
                }
            }
            setFieldError(extraMinutesOutline, omrErrorView, "");
            refreshLiveSummary();
            persistDraftSafely();
        }));
        omrContainer.addView(extraMinutesOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        omrErrorView = makeErrorLabel(context, rp);
        omrContainer.addView(omrErrorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 2, 4, 0));

        rulesCard.addView(omrContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
    }

    private void buildLiveSummaryCard(Context context, Theme.ResourcesProvider rp) {
        liveSummaryCard = new LinearLayout(context);
        liveSummaryCard.setOrientation(LinearLayout.VERTICAL);
        liveSummaryCard.setPadding(dp(16), dp(12), dp(16), dp(14));

        liveSummaryTitleView = new TextView(context);
        liveSummaryTitleView.setText("Live Marking Simulator");
        liveSummaryTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        liveSummaryTitleView.setTypeface(AndroidUtilities.bold());
        liveSummaryCard.addView(liveSummaryTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        liveSummaryTextView = new TextView(context);
        liveSummaryTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        liveSummaryTextView.setTypeface(AndroidUtilities.bold());
        liveSummaryCard.addView(liveSummaryTextView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        updateLiveSummaryColors(rp);
    }

    private void buildSyllabusCard(Context context, Theme.ResourcesProvider rp) {
        syllabusCard = new LinearLayout(context);
        syllabusCard.setOrientation(LinearLayout.VERTICAL);
        syllabusCard.setPadding(dp(16), dp(12), dp(16), dp(14));

        // Pack 10A: Inline official syllabus PDF auto-staging bar
        stagedPdfBar = new LinearLayout(context);
        stagedPdfBar.setOrientation(LinearLayout.HORIZONTAL);
        stagedPdfBar.setGravity(Gravity.CENTER_VERTICAL);
        stagedPdfBar.setPadding(dp(10), dp(8), dp(8), dp(8));
        stagedPdfBar.setBackground(Theme.createRoundRectDrawable(
                dp(10), Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.10f)));
        stagedPdfBar.setVisibility(View.GONE);

        stagedPdfSpinner = new RadialProgressView(context, rp);
        stagedPdfSpinner.setSize(dp(16));
        stagedPdfSpinner.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        stagedPdfSpinner.setVisibility(View.GONE);
        stagedPdfBar.addView(stagedPdfSpinner, LayoutHelper.createLinear(20, 20, 0, 0, 8, 0));

        stagedPdfCheckIcon = new ImageView(context);
        stagedPdfCheckIcon.setImageResource(R.drawable.msg_select);
        stagedPdfCheckIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        stagedPdfCheckIcon.setVisibility(View.GONE);
        stagedPdfBar.addView(stagedPdfCheckIcon, LayoutHelper.createLinear(18, 18, 0, 0, 8, 0));

        stagedPdfStatusView = new TextView(context);
        stagedPdfStatusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.2f);
        stagedPdfStatusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        stagedPdfStatusView.setMaxLines(2);
        stagedPdfStatusView.setEllipsize(TextUtils.TruncateAt.END);
        stagedPdfBar.addView(stagedPdfStatusView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        stagedPdfViewBtn = new TextView(context);
        stagedPdfViewBtn.setText("View");
        stagedPdfViewBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        stagedPdfViewBtn.setTypeface(AndroidUtilities.bold());
        stagedPdfViewBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        stagedPdfViewBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        stagedPdfViewBtn.setVisibility(View.GONE);
        stagedPdfViewBtn.setOnClickListener(v -> openStagedSyllabusInViewer());
        stagedPdfBar.addView(stagedPdfViewBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 4, 0, 0, 0));

        stagedPdfRemoveBtn = new TextView(context);
        stagedPdfRemoveBtn.setText("Remove");
        stagedPdfRemoveBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        stagedPdfRemoveBtn.setTypeface(AndroidUtilities.bold());
        stagedPdfRemoveBtn.setTextColor(Theme.getColor(Theme.key_text_RedBold, rp));
        stagedPdfRemoveBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        stagedPdfRemoveBtn.setVisibility(View.GONE);
        stagedPdfRemoveBtn.setOnClickListener(v -> {
            discardStagedSyllabusPdf(false);
            persistDraftSafely();
        });
        stagedPdfBar.addView(stagedPdfRemoveBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 2, 0, 0, 0));
        syllabusCard.addView(stagedPdfBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        stagedPdfActionRow = new LinearLayout(context);
        stagedPdfActionRow.setOrientation(LinearLayout.HORIZONTAL);
        stagedPdfActionRow.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        stagedPdfActionRow.setVisibility(View.GONE);
        stagedPdfChangePaperBtn = new TextView(context);
        stagedPdfChangePaperBtn.setText(LocaleController.getString(R.string.EveSyllabusChangePaper));
        stagedPdfChangePaperBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.2f);
        stagedPdfChangePaperBtn.setTypeface(AndroidUtilities.bold());
        stagedPdfChangePaperBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        stagedPdfChangePaperBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        stagedPdfChangePaperBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(8), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp), 0.10f),
                Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp), 0.18f)));
        stagedPdfChangePaperBtn.setVisibility(View.GONE);
        stagedPdfChangePaperBtn.setOnClickListener(v -> showDiscoveryPaperPicker());
        stagedPdfActionRow.addView(stagedPdfChangePaperBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        stagedPdfChangeSubjectBtn = new TextView(context);
        stagedPdfChangeSubjectBtn.setText(LocaleController.getString(R.string.EveSyllabusChangeSubject));
        stagedPdfChangeSubjectBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.2f);
        stagedPdfChangeSubjectBtn.setTypeface(AndroidUtilities.bold());
        stagedPdfChangeSubjectBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        stagedPdfChangeSubjectBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        stagedPdfChangeSubjectBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(8), Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp), 0.10f),
                Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp), 0.18f)));
        stagedPdfChangeSubjectBtn.setVisibility(View.GONE);
        stagedPdfChangeSubjectBtn.setOnClickListener(v -> showDiscoverySubjectPicker());
        stagedPdfActionRow.addView(stagedPdfChangeSubjectBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        syllabusCard.addView(stagedPdfActionRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        updateStagedPdfBarUi();

        syllabusUrlOutline = new OutlineTextContainerView(context, rp);
        syllabusUrlOutline.setText("Official Syllabus URL (Optional)");
        syllabusUrlInput = createOutlinedEditText(
                context, syllabusUrlOutline, initialSyllabusUrl, "https://...",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, rp);
        syllabusUrlInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("syllabusUrl", "manual");
            }
            persistDraftSafely();
        }));
        syllabusCard.addView(syllabusUrlOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        syllabusOutlineBox = new OutlineTextContainerView(context, rp);
        syllabusOutlineBox.setText("Syllabus Outline / Topics Summary (Optional)");
        syllabusOutlineInput = createOutlinedEditText(
                context, syllabusOutlineBox, initialSyllabusOutline, "Unit 1: History, Unit 2: Polity...",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, rp);
        syllabusOutlineInput.setSingleLine(false);
        syllabusOutlineInput.setMinLines(3);
        syllabusOutlineInput.setMaxLines(6);
        syllabusOutlineInput.setGravity(Gravity.TOP | Gravity.START);
        syllabusOutlineInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("syllabusOutline", "manual");
            }
            persistDraftSafely();
        }));
        syllabusCard.addView(syllabusOutlineBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void buildFreeLimitCard(Context context, Theme.ResourcesProvider rp) {
        freeLimitCard = new LinearLayout(context);
        freeLimitCard.setOrientation(LinearLayout.VERTICAL);
        freeLimitCard.setPadding(dp(16), dp(10), dp(16), dp(14));

        freeLimitOutline = new OutlineTextContainerView(context, rp);
        freeLimitOutline.setText("Free Mocks Limit (first N tests unlocked)");
        freeLimitInput = createOutlinedEditText(
                context, freeLimitOutline, initialFreeLimit, "2", InputType.TYPE_CLASS_NUMBER, rp);
        freeLimitInput.addTextChangedListener(clearErrorWatcher(this::persistDraftSafely));
        freeLimitCard.addView(freeLimitOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void buildCutoffsCard(Context context, Theme.ResourcesProvider rp) {
        cutoffsCard = new LinearLayout(context);
        cutoffsCard.setOrientation(LinearLayout.VERTICAL);
        cutoffsCard.setPadding(dp(16), dp(10), dp(16), dp(14));
        rebuildCutoffCardRows(context, rp, cutoffsCard, manualCutoffOutlines, manualCutoffInputs, true);
    }

    private void buildOfficialCutoffsCard(Context context, Theme.ResourcesProvider rp) {
        officialCutoffsCard = new LinearLayout(context);
        officialCutoffsCard.setOrientation(LinearLayout.VERTICAL);
        officialCutoffsCard.setPadding(dp(16), dp(10), dp(16), dp(14));
        rebuildCutoffCardRows(context, rp, officialCutoffsCard, officialCutoffOutlines, officialCutoffInputs, false);
    }

    private void rebuildCutoffCardRows(
            Context context,
            Theme.ResourcesProvider rp,
            LinearLayout container,
            Map<String, OutlineTextContainerView> outlinesMap,
            Map<String, EditTextBoldCursor> inputsMap,
            boolean isManualCard) {
        Map<String, String> preserved = new LinkedHashMap<>();
        for (Map.Entry<String, EditTextBoldCursor> e : inputsMap.entrySet()) {
            preserved.put(e.getKey(), textOr(e.getValue(), ""));
        }
        Map<String, String> initSource = isManualCard ? initialManualCutoffStrings : initialOfficialCutoffStrings;
        for (Map.Entry<String, String> e : initSource.entrySet()) {
            if (!preserved.containsKey(e.getKey())) {
                preserved.put(e.getKey(), e.getValue());
            }
        }
        String preservedMinSample = minSampleInput != null ? textOr(minSampleInput, initialMinSample) : initialMinSample;
        String preservedYear = officialYearInput != null ? textOr(officialYearInput, initialOfficialYear) : initialOfficialYear;

        container.removeAllViews();
        outlinesMap.clear();
        inputsMap.clear();

        if (isManualCard && "auto".equals(cutoffMode)) {
            minSampleOutline = new OutlineTextContainerView(context, rp);
            minSampleOutline.setText("Smart Auto Min Sample Per Category (default 30)");
            minSampleInput = createOutlinedEditText(
                    context, minSampleOutline, preservedMinSample, "30", InputType.TYPE_CLASS_NUMBER, rp);
            minSampleInput.addTextChangedListener(clearErrorWatcher(this::persistDraftSafely));
            container.addView(minSampleOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            TextView honestNote = new TextView(context);
            honestNote.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            honestNote.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp));
            honestNote.setText("Categories below minimum attempts show \"Insufficient data\" and estimates are labeled \"Estimated (N attempts)\".");
            container.addView(honestNote, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 2, 2, 0));
            return;
        }

        if (!isManualCard) {
            officialYearOutline = new OutlineTextContainerView(context, rp);
            officialYearOutline.setText("Official Previous-Year Cutoff Year (Optional, e.g. 2024)");
            officialYearInput = createOutlinedEditText(
                    context, officialYearOutline, preservedYear, "2024", InputType.TYPE_CLASS_NUMBER, rp);
            officialYearInput.addTextChangedListener(clearErrorWatcher(() -> {
                if (!suppressDraftSave) {
                    markFieldOwner("officialYear", "manual");
                }
                persistDraftSafely();
            }));
            container.addView(officialYearOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        for (int i = 0; i < cutoffCategories.size(); i++) {
            String cat = cutoffCategories.get(i);
            OutlineTextContainerView outline = new OutlineTextContainerView(context, rp);
            outline.setText(cat + (isManualCard ? " Manual Cutoff" : " Official PY Cutoff"));
            String valStr = preserved.containsKey(cat) ? preserved.get(cat) : "";
            EditTextBoldCursor et = createOutlinedEditText(
                    context, outline, valStr, "Optional",
                    InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, rp);
            et.addTextChangedListener(clearErrorWatcher(() -> {
                clearCutoffErrors();
                refreshCutoffSanityHint();
                persistDraftSafely();
            }));
            outlinesMap.put(cat, outline);
            inputsMap.put(cat, et);
            container.addView(outline, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, i == 0 ? 0 : 8, 0, 0));
        }

        TextView err = makeErrorLabel(context, rp);
        container.addView(err, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 4, 4, 0));
        if (isManualCard) {
            cutoffErrorView = err;
            cutoffSanityHintView = new TextView(context);
            cutoffSanityHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            cutoffSanityHintView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));
            cutoffSanityHintView.setVisibility(View.GONE);
            container.addView(cutoffSanityHintView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 6, 4, 0));
        } else {
            officialCutoffErrorView = err;
        }
    }

    private void buildPromptCard(Context context, Theme.ResourcesProvider rp) {
        promptCard = new LinearLayout(context);
        promptCard.setOrientation(LinearLayout.VERTICAL);
        promptCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        promptOutline = new OutlineTextContainerView(context, rp);
        promptOutline.setText("Exam Notes / Reference Pattern (Optional)");
        promptInput = createOutlinedEditText(
                context, promptOutline, "", "Syllabus focus, paper pattern, or difficulty notes...",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, rp);
        promptInput.setSingleLine(false);
        promptInput.setMinLines(3);
        promptInput.setMaxLines(6);
        promptInput.setGravity(Gravity.TOP | Gravity.START);
        promptInput.addTextChangedListener(clearErrorWatcher(() -> {
            if (!suppressDraftSave) {
                markFieldOwner("prompt", "manual");
            }
            persistDraftSafely();
        }));
        promptCard.addView(promptOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private static TextView createChipView(Context context, String text) {
        TextView chip = new TextView(context);
        chip.setText(text);
        chip.setSingleLine(true);
        chip.setMaxLines(1);
        chip.setMinWidth(dp(44));
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(12), dp(8), dp(12), dp(8));
        return chip;
    }

    private static EditTextBoldCursor createOutlinedEditText(
            Context context,
            OutlineTextContainerView outline,
            String initialValue,
            String hint,
            int inputType,
            Theme.ResourcesProvider rp) {
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setInputType(inputType);
        et.setHint(hint);
        et.setText(initialValue != null ? initialValue : "");
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        et.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp));
        et.setCursorSize(dp(20));
        et.setCursorWidth(1.5f);
        et.setBackground(null);
        et.setPadding(dp(16), dp(14), dp(16), dp(12));
        et.setOnFocusChangeListener((v, hasFocus) -> outline.animateSelection(hasFocus ? 1f : 0f));
        outline.attachEditText(et);
        outline.addView(et, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        outline.animateSelection(false, true, false);
        return et;
    }

    private static TextView makeErrorLabel(Context context, Theme.ResourcesProvider rp) {
        TextView tv = new TextView(context);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        tv.setTextColor(Theme.getColor(Theme.key_text_RedRegular, rp));
        tv.setVisibility(View.GONE);
        return tv;
    }

    private static TextWatcher clearErrorWatcher(Runnable action) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { action.run(); }
        };
    }

    private void clearCutoffErrors() {
        for (OutlineTextContainerView o : manualCutoffOutlines.values()) if (o != null) o.animateError(0f);
        for (OutlineTextContainerView o : officialCutoffOutlines.values()) if (o != null) o.animateError(0f);
        if (cutoffErrorView != null) cutoffErrorView.setVisibility(View.GONE);
        if (officialCutoffErrorView != null) officialCutoffErrorView.setVisibility(View.GONE);
    }

    private static void setFieldError(
            @Nullable OutlineTextContainerView outline,
            @Nullable TextView errorView,
            @Nullable String message) {
        boolean hasErr = !TextUtils.isEmpty(message);
        if (outline != null) outline.animateError(hasErr ? 1f : 0f);
        if (errorView != null) {
            errorView.setText(hasErr ? message : "");
            errorView.setVisibility(hasErr ? View.VISIBLE : View.GONE);
        }
    }

    private void updateNegChipStyles(Theme.ResourcesProvider rp) {
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        for (int i = 0; i < NEG_PRESETS.length; i++) {
            TextView chip = negChipViews[i];
            if (chip == null) continue;
            String p = NEG_PRESETS[i];
            boolean active = ("Custom".equals(p) && customNegVisible)
                    || (!"Custom".equals(p) && !customNegVisible && p.equals(selectedNeg));
            chip.setTextColor(active ? accent : black);
            chip.setBackground(Theme.createRoundRectDrawable(
                    dp(8), active ? Theme.multAlpha(accent, 0.16f) : gray));
        }
    }

    private void updateBlankChipStyles(Theme.ResourcesProvider rp) {
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        for (int i = 0; i < BLANK_PRESETS.length; i++) {
            TextView chip = blankChipViews[i];
            if (chip == null) continue;
            String p = BLANK_PRESETS[i];
            boolean active = ("Custom".equals(p) && customBlankVisible)
                    || (!"Custom".equals(p) && !customBlankVisible && p.equals(selectedBlank));
            chip.setTextColor(active ? accent : black);
            chip.setBackground(Theme.createRoundRectDrawable(
                    dp(8), active ? Theme.multAlpha(accent, 0.16f) : gray));
        }
    }

    private void updateLiveSummaryColors(Theme.ResourcesProvider rp) {
        if (liveSummaryTitleView != null) {
            liveSummaryTitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        }
        if (liveSummaryTextView != null) {
            liveSummaryTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        }
    }

    private void refreshCutoffSanityHint() {
        if (cutoffSanityHintView == null) return;
        if (!"manual".equals(cutoffMode)) {
            cutoffSanityHintView.setVisibility(View.GONE);
            return;
        }
        String[] cats = cutoffCategories.toArray(new String[0]);
        String[] vals = new String[cats.length];
        for (int i = 0; i < cats.length; i++) {
            vals[i] = textOr(manualCutoffInputs.get(cats[i]), "");
        }
        String hint = buildCutoffSanityHint(cats, vals);
        cutoffSanityHintView.setText(hint);
        cutoffSanityHintView.setVisibility(hint.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private EveAdminModels.MarkingRules buildCurrentMarkingRules() {
        int qCount = parseBoundedPositive(textOr(countInput, initialCount), 25);
        String wrongRaw = customNegVisible ? textOr(customNegInput, "0") : selectedNeg;
        String blankRaw = customBlankVisible ? textOr(customBlankInput, "0") : selectedBlank;
        return EveAdminExamEditorHelper.buildMarkingRules(
                qCount,
                textOr(totalMarksInput, String.valueOf(qCount)),
                wrongRaw,
                omrFifthOptionEnabled,
                "0",
                blankRaw,
                textOr(disqualifyPctInput, "10"),
                textOr(extraMinutesInput, "0"));
    }

    private void refreshLiveSummary() {
        if (liveSummaryTextView == null) return;
        EveAdminModels.MarkingRules rules = buildCurrentMarkingRules();
        int mins = parseBoundedPositive(textOr(minutesInput, initialMinutes), 60);
        StringBuilder sb = new StringBuilder(rules.formatSimulatorSummary());
        sb.append(" \u00b7 ").append(mins).append(" min");
        if (!sections.isEmpty()) {
            int secSum = 0;
            for (EveAdminModels.ExamSectionItem s : sections) secSum += s.questionCount;
            sb.append(" \u00b7 ").append(sections.size()).append(" sections (").append(secSum).append("/").append(rules.questionCount).append(" Qs)");
        }
        liveSummaryTextView.setText(sb.toString());
    }

    private static int parseBoundedPositive(@Nullable String raw, int fallback) {
        try {
            int val = Integer.parseInt(raw != null ? raw.trim() : "");
            return val > 0 ? val : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    @NonNull
    public static String buildCutoffSanityHint(@Nullable String[] categories, @Nullable String[] rawValues) {
        if (categories == null || rawValues == null) return "";
        Double gen = null;
        Double sc = null;
        Double st = null;
        int len = Math.min(categories.length, rawValues.length);
        for (int i = 0; i < len; i++) {
            String raw = rawValues[i] != null ? rawValues[i].trim() : "";
            if (raw.isEmpty()) continue;
            try {
                double d = Double.parseDouble(raw);
                if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0) continue;
                String cat = categories[i];
                if (d > 100.0) {
                    return "Hint: " + cat + " cutoff (" + formatNumericCompact(d) + ") is > 100 \u2014 verify if using marks instead of %.";
                }
                if ("General".equalsIgnoreCase(cat)) gen = d;
                else if ("SC".equalsIgnoreCase(cat)) sc = d;
                else if ("ST".equalsIgnoreCase(cat)) st = d;
            } catch (NumberFormatException ignored) {
                // Benign fallback: ignore non-numeric partial user input in cutoff sanity hint.
            }
        }
        if (gen != null && ((sc != null && gen < sc) || (st != null && gen < st))) {
            return "Hint: General cutoff is lower than SC/ST cutoff \u2014 double check before saving.";
        }
        return "";
    }

    private static String formatNumericCompact(double val) {
        if (Math.abs(val - Math.rint(val)) < 1e-6) {
            return String.valueOf((long) Math.rint(val));
        }
        return String.valueOf(val);
    }

    @NonNull
    public static String formatLiveRuleSummary(
            int qCount,
            int minutes,
            @Nullable String negRaw,
            @Nullable String language,
            @Nullable String publishMode) {
        String cleanNeg = negRaw != null ? negRaw.trim() : "0";
        String negLabel = (cleanNeg.isEmpty() || "0".equals(cleanNeg) || "0.0".equals(cleanNeg))
                ? "0 neg"
                : ("-" + cleanNeg + " neg");
        String cleanLang = language != null ? language.trim().toLowerCase(Locale.US) : "";
        String langLabel = "hindi".equals(cleanLang) ? "Hindi" : ("english".equals(cleanLang) ? "English" : "Bilingual");
        String modeLabel = EveAdminDialogUi.formatPublishModeLabel(publishMode);
        return String.format(Locale.US, "%d Qs \u2022 %d min \u2022 %s \u2022 %s \u2022 %s",
                Math.max(1, qCount), Math.max(1, minutes), negLabel, langLabel, modeLabel);
    }

    private void updateEditorColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        for (OutlineTextContainerView o : new OutlineTextContainerView[] {
                nameOutline, categoryOutline, minutesOutline, countOutline, totalMarksOutline,
                customNegOutline, customBlankOutline, disqualifyPctOutline, extraMinutesOutline,
                syllabusUrlOutline, syllabusOutlineBox, freeLimitOutline, minSampleOutline,
                officialYearOutline, promptOutline
        }) {
            if (o != null) o.updateColor();
        }
        for (OutlineTextContainerView o : manualCutoffOutlines.values()) if (o != null) o.updateColor();
        for (OutlineTextContainerView o : officialCutoffOutlines.values()) if (o != null) o.updateColor();

        int blueHeader = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp);
        if (nameInput != null) {
            nameInput.setBackground(null);
            EditTextBoldCursor innerName = nameInput.getEditText();
            if (innerName != null) {
                innerName.setHideLine(true);
                innerName.setBackground(null);
                innerName.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp));
                innerName.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                innerName.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
            }
        }
        if (suggestClearBtn != null) {
            suggestClearBtn.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, rp));
        }
        if (suggestProgressView != null) {
            suggestProgressView.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        }
        if (aiFillBannerTextView != null) {
            aiFillBannerTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        }
        if (aiFillBannerExtraView != null) {
            aiFillBannerExtraView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));
        }
        if (suggestStatusView != null) suggestStatusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp));
        if (suggestionsContainer != null) {
            suggestionsContainer.setBackground(Theme.createRoundRectDrawable(
                    dp(12), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        }
        if (negLabelView != null) negLabelView.setTextColor(blueHeader);
        if (omrToggleTitleView != null) omrToggleTitleView.setTextColor(blueHeader);
        if (blankLabelView != null) blankLabelView.setTextColor(blueHeader);
        if (cutoffSanityHintView != null) cutoffSanityHintView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));

        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
        updateLiveSummaryColors(rp);
        if (doneButton != null) doneButton.updateColors(rp);
    }

    private void syncDoneButtonState() {
        if (doneButton != null && nameInput != null) {
            boolean nonEmpty = !EveAnimatedEmojiHelper.encode(nameInput.getText()).trim().isEmpty();
            doneButton.setReady(nonEmpty);
        }
    }

    private boolean hasUnsavedChanges() {
        if (nameInput == null) return false;
        String curName = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
        String curCat = categoryInput != null
                ? (categoryInput.getText() != null ? categoryInput.getText().toString().trim() : "")
                : initialCategory;
        String curMin = textOr(minutesInput, "");
        String curCount = textOr(countInput, "");
        String curMarks = textOr(totalMarksInput, "");
        String curNeg = customNegVisible ? textOr(customNegInput, "") : selectedNeg;
        String curUrl = textOr(syllabusUrlInput, "");
        String curOutline = textOr(syllabusOutlineInput, "");
        String curPrompt = promptInput != null ? textOr(promptInput, "") : "";
        return !TextUtils.equals(curName, initialName.trim())
                || !TextUtils.equals(curCat, initialCategory)
                || !TextUtils.equals(curMin, initialMinutes)
                || !TextUtils.equals(curCount, initialCount)
                || !TextUtils.equals(curMarks, initialTotalMarks)
                || !TextUtils.equals(curNeg, initialNeg)
                || !TextUtils.equals(selectedPublishMode, initialPublishMode)
                || !TextUtils.equals(selectedLanguage, initialLanguage)
                || !TextUtils.equals(curUrl, initialSyllabusUrl)
                || !TextUtils.equals(curOutline, initialSyllabusOutline)
                || pendingAvatarBytes != null
                || pendingAvatarRemoved
                || !stagedSyllabusUrl.isEmpty()
                || clearPendingSyllabus
                || !activeBundleSubExams.isEmpty()
                || !curPrompt.isEmpty();
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        // 1. Atomic Bundle Banner (shown only when a multi-paper bundle is active)
        if (!activeBundleSubExams.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CLEAR_BUNDLE,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_folders,
                    "Atomic Sub-Exam Bundle Active",
                    "Creates " + activeBundleSubExams.size() + " child exams atomically on save (tap to detach)",
                    activeBundleSubExams.size() + " papers"));
            items.add(UItem.asShadow(null));
        }

        // 2. Identity & Inline Avatar Picker (with clean online-only autocomplete in New Exam)
        items.add(UItem.asHeader(mode == MODE_CREATE_SUB_EXAM ? "Sub-Exam Identity & DP" : "Exam Identity & DP"));
        if (identityCard != null) {
            items.add(UItem.asCustom(ID_IDENTITY_CARD, identityCard));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PICK_AVATAR,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_photos,
                "Pick DP / Telegram Emoji",
                pendingAvatarBytes != null ? "Custom avatar queued for upload" : (!avatarEmoji.isEmpty() ? "Emoji avatar active" : "Photo, camera, or animated Telegram emoji"),
                pendingAvatarRemoved ? "Removed" : (pendingAvatarBytes != null ? "Ready" : "Choose")));

        // EVE-4B Batch 2.2 (R7): Context-sensitive top-inline Syllabus PDF & Official Link bar
        // placed directly underneath Exam Name (reusing existing controls — zero duplicates!).
        // Stays hidden on blank initial New Exam screen; expands automatically while active.
        boolean showTopSyllabusBar = isTopSyllabusBarActive();
        lastTopSyllabusBarVisible = showTopSyllabusBar;
        if (showTopSyllabusBar) {
            String topStagedLabel = "";
            if (!stagedSyllabusUrl.isEmpty() && !clearPendingSyllabus) {
                String namePart = !stagedSyllabusFileName.isEmpty() ? stagedSyllabusFileName : "Official Syllabus.pdf";
                String sizePart = stagedSyllabusSizeBytes > 0L
                        ? (" (" + AndroidUtilities.formatFileSize(stagedSyllabusSizeBytes) + ")")
                        : "";
                EveAdminExamEditorHelper.VerificationBadgeVisual topVis =
                        EveAdminExamEditorHelper.resolveVerificationBadgeVisual(
                                stagedVerificationStatus, stagedCaptureMethod, stagedMirrorSourceUrl);
                topStagedLabel = (topVis == EveAdminExamEditorHelper.VerificationBadgeVisual.VERIFIED_GREEN
                        ? "\u2713 Verified Official: "
                        : (topVis == EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE
                                ? "\u2713 Official PDF: "
                                : "Unverified PDF: ")) + namePart + sizePart;
            }
            String topSylStatus = !topStagedLabel.isEmpty() ? topStagedLabel
                    : (!initialSyllabusFileName.isEmpty() && !clearPendingSyllabus ? initialSyllabusFileName : "No PDF attached");
            if (syllabusCard != null) {
                items.add(UItem.asCustom(ID_SYLLABUS_CARD, syllabusCard));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SYLLABUS_PDF,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_link,
                    "Upload Syllabus PDF",
                    topSylStatus,
                    !stagedSyllabusUrl.isEmpty() || !initialSyllabusFileName.isEmpty() ? "Replace" : "Pick PDF"));
            String topEditorName = !linkedOfficialName.isEmpty()
                    ? linkedOfficialName
                    : (nameInput != null && nameInput.getText() != null
                            ? EveAnimatedEmojiHelper.encode(nameInput.getText()).trim()
                            : "");
            String topResolvedPortalUrl = resolveInAppPortal(topEditorName);
            String topPortalSub = !topResolvedPortalUrl.isEmpty()
                    ? topResolvedPortalUrl
                    : "Browse official .gov.in portal & auto-catch PDF";
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_OPEN_OFFICIAL_SITE,
                    IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.msg_openin,
                    "Open Official Site",
                    topPortalSub,
                    "Open"));
        }

        items.add(UItem.asShadow(mode == MODE_CREATE_SUB_EXAM
                ? "Sub-exams start with all parent defaults and can override any rule."
                : "Exam names support Telegram emojis and custom DP."));

        // 3. Marking Rules & OMR 5th-Option + Live Simulator
        items.add(UItem.asHeader("Marking Scheme & OMR 5th-Option"));
        if (rulesCard != null) {
            items.add(UItem.asCustom(ID_RULES_CARD, rulesCard));
        }
        if (liveSummaryCard != null) {
            items.add(UItem.asCustom(ID_LIVE_SIMULATOR_CARD, liveSummaryCard));
        }
        items.add(UItem.asShadow(null));

        // 4. Optional Sections Builder (Collapsible)
        items.add(UItem.asHeader("Sections Builder (Optional)"));
        int secSum = 0;
        for (EveAdminModels.ExamSectionItem s : sections) secSum += s.questionCount;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SECTION_TOGGLE,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_list,
                expandSections ? "Hide Sections Builder" : "Configure Exam Sections",
                sections.isEmpty() ? "Optional (split into Part A / Part B or subjects)" : (sections.size() + " sections \u2022 Sum " + secSum + " Qs"),
                sections.isEmpty() ? "Optional" : (sections.size() + " sec")));
        if (expandSections) {
            for (int i = 0; i < sections.size(); i++) {
                EveAdminModels.ExamSectionItem sec = sections.get(i);
                StringBuilder secSub = new StringBuilder();
                secSub.append(sec.questionCount).append(" Qs");
                if (sec.marksPerQuestionNum > 0) {
                    secSub.append(" \u2022 ").append(sec.marksPerQuestionNum).append("/").append(sec.marksPerQuestionDen).append(" marks/Q");
                }
                if (sec.timeLimitMinutes > 0) {
                    secSub.append(" \u2022 ").append(sec.timeLimitMinutes).append("m limit");
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_SECTION_ROW_BASE + i,
                        IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                        R.drawable.msg_edit,
                        (i + 1) + ". " + sec.name,
                        secSub.toString(),
                        "Edit"));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SECTION_ADD,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_add,
                    "+ Add Section",
                    "Set section name, question count, optional marks & time",
                    null));
        }
        items.add(UItem.asShadow(null));

        // 5. Target Exam Date (Syllabus PDF & Official Link controls relocated right below Exam Name)
        items.add(UItem.asHeader("Target Exam Date"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TARGET_DATE,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_calendar,
                "Target Exam Date (Optional)",
                targetExamDate.isEmpty() ? "Optional countdown date (YYYY-MM-DD)" : targetExamDate,
                targetExamDate.isEmpty() ? "Not set" : targetExamDate));
        items.add(UItem.asShadow(null));

        // 6. Access Rules, Visibility & Module Toggles
        items.add(UItem.asHeader("Access Rule & Module Toggles"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PUBLISH_MODE,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_folders,
                "Publish Mode",
                "Controls visibility in the student exam catalog",
                EveAdminDialogUi.formatPublishModeLabel(selectedPublishMode)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LANGUAGE_MODE,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_translate,
                "Default Paper Language",
                "Used for mock tests & student pre-test selector",
                formatLanguagePickerLabel(selectedLanguage)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ACCESS_RULE,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.settings_premium,
                "Access Rule",
                "Enforced server-side before starting attempts",
                formatAccessRuleLabel(accessRule)));
        if ("first_n_free".equals(accessRule) && freeLimitCard != null) {
            items.add(UItem.asCustom(ID_FREE_LIMIT_CARD, freeLimitCard));
        }
        items.add(UItem.asCheck(ID_MOD_FULL, "Full-Length Mocks").setChecked(enableFullTests));
        items.add(UItem.asCheck(ID_MOD_TOPIC, "Topic-Wise Tests").setChecked(enableTopicTests));
        items.add(UItem.asCheck(ID_MOD_PYQ, "PYQ Papers").setChecked(enablePyqTests));
        items.add(UItem.asCheck(ID_MOD_LEADERBOARD, "Leaderboard & Ranks").setChecked(enableLeaderboard));
        items.add(UItem.asShadow(null));

        // 7. Cutoffs (Collapsible) + Official Previous-Year Cutoff
        items.add(UItem.asHeader("Cutoffs & Official Benchmarks"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CUTOFF_MODE,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_stats,
                "Cutoff Mode",
                formatCutoffModeSubtitle(cutoffMode),
                formatCutoffModeLabel(cutoffMode)));
        if (!"off".equals(cutoffMode) && cutoffsCard != null) {
            items.add(UItem.asCustom(ID_CUTOFF_CARD, cutoffsCard));
            if ("manual".equals(cutoffMode)) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_CUTOFF_ADD_CAT,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_add,
                        "+ Add Custom Cutoff Category",
                        "Supports TSP / Non-TSP, Widow, Ex-Serviceman, etc.",
                        null));
            }
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_OFFICIAL_CUTOFFS_TOGGLE,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.msg_calendar2,
                expandOfficialCutoffs ? "Hide Official Previous-Year Cutoff" : "Official Previous-Year Cutoff (+ Year)",
                "Optional benchmark separated cleanly from Smart Auto estimates",
                expandOfficialCutoffs ? "Hide" : "Configure"));
        if (expandOfficialCutoffs && officialCutoffsCard != null) {
            items.add(UItem.asCustom(ID_OFFICIAL_CUTOFFS_CARD, officialCutoffsCard));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CUTOFF_ADD_CAT,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_add,
                    "+ Add Custom Category Row",
                    "Applies to both manual & official previous-year cutoffs",
                    null));
        }
        items.add(UItem.asShadow(null));

        // 8. Optional Exam Notes / Prompt
        if (promptCard != null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PROMPT_TOGGLE,
                    IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_edit,
                    expandPromptNotes ? "Hide Pattern Notes" : "Pattern / Reference Notes (Optional)",
                    "Optional admin notes",
                    expandPromptNotes ? "Hide" : "Expand"));
            if (expandPromptNotes) {
                items.add(UItem.asCustom(ID_PROMPT_CARD, promptCard));
            }
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || saving) return;
        if (item.id == ID_CLEAR_BUNDLE) {
            activeBundleSubExams.clear();
            updateList();
        } else if (item.id == ID_PICK_AVATAR) {
            openAvatarPicker();
        } else if (item.id == ID_SECTION_TOGGLE) {
            expandSections = !expandSections;
            updateList();
        } else if (item.id == ID_SECTION_ADD) {
            openSectionEditorDialog(-1);
        } else if (item.id >= ID_SECTION_ROW_BASE && item.id < ID_SECTION_ROW_BASE + sections.size()) {
            openSectionActionsDialog(item.id - ID_SECTION_ROW_BASE);
        } else if (item.id == ID_SYLLABUS_TOGGLE) {
            expandSyllabus = !expandSyllabus;
            updateList();
        } else if (item.id == ID_SYLLABUS_PDF) {
            launchSyllabusPdfPicker();
        } else if (item.id == ID_OPEN_OFFICIAL_SITE) {
            launchOfficialPortalWebView();
        } else if (item.id == ID_TARGET_DATE) {
            openTargetDatePicker();
        } else if (item.id == ID_PUBLISH_MODE) {
            openPublishModePicker();
        } else if (item.id == ID_LANGUAGE_MODE) {
            openLanguagePicker();
        } else if (item.id == ID_ACCESS_RULE) {
            openAccessRulePicker();
        } else if (item.id == ID_MOD_FULL) {
            enableFullTests = !enableFullTests;
            updateList();
            persistDraftSafely();
        } else if (item.id == ID_MOD_TOPIC) {
            enableTopicTests = !enableTopicTests;
            updateList();
            persistDraftSafely();
        } else if (item.id == ID_MOD_PYQ) {
            enablePyqTests = !enablePyqTests;
            updateList();
            persistDraftSafely();
        } else if (item.id == ID_MOD_LEADERBOARD) {
            enableLeaderboard = !enableLeaderboard;
            updateList();
            persistDraftSafely();
        } else if (item.id == ID_CUTOFF_MODE) {
            openCutoffModePicker();
        } else if (item.id == ID_CUTOFF_ADD_CAT) {
            openAddCustomCutoffCategoryDialog();
        } else if (item.id == ID_OFFICIAL_CUTOFFS_TOGGLE) {
            expandOfficialCutoffs = !expandOfficialCutoffs;
            updateList();
        } else if (item.id == ID_PROMPT_TOGGLE) {
            expandPromptNotes = !expandPromptNotes;
            updateList();
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void openSectionEditorDialog(int editIndex) {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        EveAdminModels.ExamSectionItem existingSec = (editIndex >= 0 && editIndex < sections.size()) ? sections.get(editIndex) : null;

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));

        EditTextBoldCursor nameEt = new EditTextBoldCursor(act);
        nameEt.setHint("Section Name (e.g. Reasoning / Part A)");
        if (existingSec != null) nameEt.setText(existingSec.name);
        nameEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        box.addView(nameEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        EditTextBoldCursor qsEt = new EditTextBoldCursor(act);
        qsEt.setHint("Question Count (e.g. 25)");
        qsEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (existingSec != null) qsEt.setText(String.valueOf(existingSec.questionCount));
        qsEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        box.addView(qsEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        EditTextBoldCursor marksEt = new EditTextBoldCursor(act);
        marksEt.setHint("Optional Marks/Question Override (e.g. 2 or 4/3)");
        if (existingSec != null && existingSec.marksPerQuestionNum > 0) {
            marksEt.setText(existingSec.marksPerQuestionDen == 1
                    ? String.valueOf(existingSec.marksPerQuestionNum)
                    : (existingSec.marksPerQuestionNum + "/" + existingSec.marksPerQuestionDen));
        }
        marksEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        box.addView(marksEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        EditTextBoldCursor timeEt = new EditTextBoldCursor(act);
        timeEt.setHint("Optional Sectional Time Limit (minutes, 0 = none)");
        timeEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (existingSec != null && existingSec.timeLimitMinutes > 0) {
            timeEt.setText(String.valueOf(existingSec.timeLimitMinutes));
        }
        timeEt.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        box.addView(timeEt, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        new AlertDialog.Builder(act, rp)
                .setTitle(existingSec == null ? "Add Exam Section" : "Edit Section")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    String sName = nameEt.getText() != null ? nameEt.getText().toString().trim() : "";
                    int sQs = parseBoundedPositive(qsEt.getText() != null ? qsEt.getText().toString() : "", 0);
                    if (sName.isEmpty() || sQs <= 0) {
                        if (BulletinFactory.canShowBulletin(this)) {
                            BulletinFactory.of(this).createErrorBulletin("Section needs a name and question count >= 1.").show();
                        }
                        return;
                    }
                    int[] mpqFrac = new int[] { 0, 1 };
                    String mRaw = marksEt.getText() != null ? marksEt.getText().toString().trim() : "";
                    if (!mRaw.isEmpty()) {
                        mpqFrac = EveAdminModels.MarkingRules.parseRatio(mRaw);
                    }
                    int sTime = 0;
                    String tRaw = timeEt.getText() != null ? timeEt.getText().toString().trim() : "";
                    if (!tRaw.isEmpty()) {
                        try { sTime = Math.max(0, Integer.parseInt(tRaw)); } catch (NumberFormatException ignored) { /* Benign fallback: treat non-numeric section time input as 0. */ }
                    }
                    String secId = existingSec != null && !existingSec.id.isEmpty() ? existingSec.id : ("sec_" + System.currentTimeMillis());
                    EveAdminModels.ExamSectionItem nextItem = new EveAdminModels.ExamSectionItem(
                            secId, sName, sQs, mpqFrac[0], mpqFrac[1], sTime);
                    if (editIndex >= 0 && editIndex < sections.size()) {
                        sections.set(editIndex, nextItem);
                    } else {
                        sections.add(nextItem);
                    }
                    markFieldOwner("sections", "manual");
                    refreshLiveSummary();
                    updateList();
                    persistDraftSafely();
                })
                .show();
    }

    private void openSectionActionsDialog(int idx) {
        if (idx < 0 || idx >= sections.size()) return;
        EveAdminModels.ExamSectionItem sec = sections.get(idx);
        List<CharSequence> labels = new ArrayList<>();
        List<Integer> icons = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        labels.add("Edit Section");
        icons.add(R.drawable.msg_edit);
        actions.add(() -> openSectionEditorDialog(idx));

        if (idx > 0) {
            labels.add("Move Up");
            icons.add(R.drawable.msg_forward);
            actions.add(() -> {
                Collections.swap(sections, idx, idx - 1);
                refreshLiveSummary();
                updateList();
                persistDraftSafely();
            });
        }
        if (idx < sections.size() - 1) {
            labels.add("Move Down");
            icons.add(R.drawable.msg_download);
            actions.add(() -> {
                Collections.swap(sections, idx, idx + 1);
                refreshLiveSummary();
                updateList();
                persistDraftSafely();
            });
        }
        labels.add("Delete Section");
        icons.add(R.drawable.msg_delete);
        actions.add(() -> {
            sections.remove(idx);
            markFieldOwner("sections", "manual");
            refreshLiveSummary();
            updateList();
            persistDraftSafely();
        });

        int[] iconArr = new int[icons.size()];
        for (int i = 0; i < icons.size(); i++) iconArr[i] = icons.get(i);
        EveAdminDialogUi.showIconActionSheet(
                this,
                sec.name,
                labels.toArray(new CharSequence[0]),
                iconArr,
                which -> {
                    if (which >= 0 && which < actions.size()) {
                        actions.get(which).run();
                    }
                });
    }

    private void openTargetDatePicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        Calendar cal = Calendar.getInstance();
        if (targetExamDate.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
            try {
                String[] parts = targetExamDate.split("-");
                cal.set(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]) - 1, Integer.parseInt(parts[2]));
            } catch (Exception ignored) {
                FileLog.e("EveAdminExamEditor: invalid targetExamDate " + targetExamDate, ignored);
            }
        }
        DatePickerDialog dlg = new DatePickerDialog(
                act,
                (view, y, m, d) -> {
                    targetExamDate = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d);
                    updateList();
                    persistDraftSafely();
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH));
        if (!targetExamDate.isEmpty()) {
            dlg.setButton(DatePickerDialog.BUTTON_NEUTRAL, "Clear Date", (d, w) -> {
                targetExamDate = "";
                updateList();
                persistDraftSafely();
            });
        }
        dlg.show();
    }

    private void openPublishModePicker() {
        final String[] modeLabels = mode == MODE_CREATE_SUB_EXAM
                ? new String[] { "Live", "Paused", "Inherit" }
                : new String[] { "Inherit", "Live", "Paused", "Draft", "Archived" };
        final String[] modeValues = mode == MODE_CREATE_SUB_EXAM
                ? new String[] { "live", "paused", "inherit" }
                : new String[] { "inherit", "live", "paused", "draft", "archived" };
        final int[] icons = mode == MODE_CREATE_SUB_EXAM
                ? new int[] { R.drawable.msg_select, R.drawable.msg_block, R.drawable.msg_folders }
                : new int[] { R.drawable.msg_folders, R.drawable.msg_select, R.drawable.msg_block, R.drawable.msg_edit, R.drawable.msg_archive };
        CharSequence[] displayLabels = new CharSequence[modeLabels.length];
        for (int i = 0; i < modeValues.length; i++) {
            displayLabels[i] = (modeValues[i].equals(selectedPublishMode) ? "\u2713 " : "") + modeLabels[i];
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Select Publish Mode",
                displayLabels,
                icons,
                which -> {
                    selectedPublishMode = modeValues[which];
                    refreshLiveSummary();
                    updateList();
                    persistDraftSafely();
                });
    }

    private void openLanguagePicker() {
        final String[] langLabels = new String[] { "Bilingual (EN + HI)", "English Only", "Hindi Only" };
        final String[] langValues = new String[] { "bilingual", "english", "hindi" };
        final int[] langIcons = new int[] { R.drawable.msg_translate, R.drawable.msg_info, R.drawable.msg_edit };
        CharSequence[] displayLangs = new CharSequence[langLabels.length];
        for (int i = 0; i < langValues.length; i++) {
            displayLangs[i] = (langValues[i].equals(selectedLanguage) ? "\u2713 " : "") + langLabels[i];
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Default Paper Language",
                displayLangs,
                langIcons,
                which -> {
                    selectedLanguage = langValues[which];
                    refreshLiveSummary();
                    updateList();
                    persistDraftSafely();
                });
    }

    private void openAccessRulePicker() {
        final String[] labels = new String[] {
                ("free".equals(accessRule) ? "\u2713 " : "") + "Free for All",
                ("premium".equals(accessRule) ? "\u2713 " : "") + "Premium Only",
                ("first_n_free".equals(accessRule) ? "\u2713 " : "") + "First N Mocks Free"
        };
        final String[] values = new String[] { "free", "premium", "first_n_free" };
        final int[] icons = new int[] { R.drawable.msg_select, R.drawable.settings_premium, R.drawable.msg_fave };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Student Access Rule",
                labels,
                icons,
                which -> {
                    accessRule = values[which];
                    updateList();
                    persistDraftSafely();
                });
    }

    private void openCutoffModePicker() {
        final String[] labels = new String[] {
                ("off".equals(cutoffMode) ? "\u2713 " : "") + "Off",
                ("manual".equals(cutoffMode) ? "\u2713 " : "") + "Manual Override",
                ("auto".equals(cutoffMode) ? "\u2713 " : "") + "Smart Auto (Estimated)"
        };
        final String[] values = new String[] { "off", "manual", "auto" };
        final int[] icons = new int[] { R.drawable.msg_block, R.drawable.msg_edit, R.drawable.msg_stats };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Select Cutoff Mode",
                labels,
                icons,
                which -> {
                    cutoffMode = values[which];
                    if (cutoffsCard != null && getParentActivity() != null) {
                        rebuildCutoffCardRows(cutoffsCard.getContext(), getResourceProvider(),
                                cutoffsCard, manualCutoffOutlines, manualCutoffInputs, true);
                    }
                    clearCutoffErrors();
                    refreshCutoffSanityHint();
                    updateList();
                    persistDraftSafely();
                });
    }

    private void openAddCustomCutoffCategoryDialog() {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        EditTextBoldCursor et = new EditTextBoldCursor(act);
        et.setHint("e.g. TSP / Non-TSP, Widow, Ex-Serviceman");
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        LinearLayout wrap = new LinearLayout(act);
        wrap.setPadding(dp(20), dp(8), dp(20), dp(4));
        wrap.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        new AlertDialog.Builder(act, rp)
                .setTitle("Add Cutoff Category")
                .setView(wrap)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add", (d, w) -> {
                    String cat = et.getText() != null ? et.getText().toString().trim() : "";
                    if (cat.isEmpty() || containsCategoryIgnoreCase(cutoffCategories, cat)) {
                        return;
                    }
                    cutoffCategories.add(cat);
                    if (cutoffsCard != null && officialCutoffsCard != null) {
                        Context ctx = cutoffsCard.getContext();
                        rebuildCutoffCardRows(ctx, rp, cutoffsCard, manualCutoffOutlines, manualCutoffInputs, true);
                        rebuildCutoffCardRows(ctx, rp, officialCutoffsCard, officialCutoffOutlines, officialCutoffInputs, false);
                    }
                    updateList();
                })
                .show();
    }

    private String currentDraftKey() {
        return EveAdminExamEditorHelper.buildDraftKey(
                mode,
                existing != null ? existing.id : null,
                parentExam != null ? parentExam.id : null);
    }

    private void persistDraftSafely() {
        if (suppressDraftSave || saving || destroyed || nameInput == null) return;
        if (ApplicationLoader.applicationContext == null) return;
        try {
            final String nameSnap = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
            final String catSnap = categoryInput != null
                    ? (categoryInput.getText() != null ? categoryInput.getText().toString().trim() : "")
                    : initialCategory;
            final String minsSnap = textOr(minutesInput, initialMinutes);
            final String countSnap = textOr(countInput, initialCount);
            final String marksSnap = textOr(totalMarksInput, initialTotalMarks);
            final String negSnap = negativeMarkUnresolved ? "" : (customNegVisible ? textOr(customNegInput, "") : selectedNeg);
            final boolean omrSnap = omrFifthOptionEnabled;
            final String blankSnap = customBlankVisible ? textOr(customBlankInput, "") : selectedBlank;
            final String dqSnap = textOr(disqualifyPctInput, initialDisqualifyPct);
            final String extraSnap = textOr(extraMinutesInput, initialExtraMinE);
            final String pubSnap = selectedPublishMode;
            final String langSnap = selectedLanguage;
            final String sylUrlSnap = textOr(syllabusUrlInput, "");
            final String sylOutSnap = textOr(syllabusOutlineInput, "");
            final String targetDateSnap = targetExamDate;
            final String accessSnap = accessRule;
            final String freeLimSnap = textOr(freeLimitInput, initialFreeLimit);
            final boolean fullSnap = enableFullTests;
            final boolean topicSnap = enableTopicTests;
            final boolean pyqSnap = enablePyqTests;
            final boolean lbSnap = enableLeaderboard;
            final String cutoffModeSnap = cutoffMode;
            final String minSampleSnap = textOr(minSampleInput, initialMinSample);
            final Map<String, String> manCutoffsSnap = new LinkedHashMap<>(collectStringMap(manualCutoffInputs));
            final String offYearSnap = textOr(officialYearInput, "");
            final Map<String, String> offCutoffsSnap = new LinkedHashMap<>(collectStringMap(officialCutoffInputs));
            final String promptSnap = promptInput != null ? textOr(promptInput, "") : "";
            final List<EveAdminModels.ExamSectionItem> secsSnap = new ArrayList<>(sections);
            final EveAdminModels.SyllabusIdentityRequest idSnap = buildCurrentIdentityRequest();
            final Map<String, String> ownersSnap = new LinkedHashMap<>(fieldOwners);
            final String stagedUrlSnap = stagedSyllabusUrl;
            final String stagedFileSnap = stagedSyllabusFileName;
            final String stagedOfficialUrlSnap = stagedOfficialSyllabusUrl;
            final String stagedSourceKindSnap = stagedSourceKind;
            final String stagedShaSnap = stagedSyllabusSha256;
            final long stagedSizeSnap = stagedSyllabusSizeBytes;
            final String stagedDocIdSnap = stagedDocumentId;
            final String stagedCapSnap = stagedCaptureMethod;
            final String stagedVerSnap = stagedVerificationStatus;
            final EveAdminModels.ExtractedWrittenCredentials stagedCredsSnap = stagedExtractedCredentials;
            final List<String> stagedConflictsSnap = new ArrayList<>(stagedCredentialConflicts);
            final List<String> papersSnap = new ArrayList<>(availableDiscoveryPapers);
            final List<String> subjectsSnap = new ArrayList<>(availableDiscoverySubjects);
            final String draftKey = currentDraftKey();
            final int account = UserConfig.selectedAccount;
            final String ownerUidSnap = boundOwnerUid;
            final long writeSeq = draftMutationSeq.incrementAndGet();
            Utilities.globalQueue.postRunnable(() -> {
                try {
                    if (writeSeq < draftMutationSeq.get()) return;
                    String rawJson = EveAdminExamEditorHelper.serializeDraftJson(
                            nameSnap, catSnap, minsSnap, countSnap, marksSnap, negSnap,
                            omrSnap, "0", blankSnap, dqSnap, extraSnap,
                            pubSnap, langSnap, sylUrlSnap, sylOutSnap, targetDateSnap,
                            accessSnap, freeLimSnap, fullSnap, topicSnap, pyqSnap, lbSnap,
                            cutoffModeSnap, minSampleSnap, manCutoffsSnap, offYearSnap, offCutoffsSnap,
                            promptSnap, secsSnap);
                    JSONObject obj = EveAdminExamEditorHelper.parseDraftJson(rawJson);
                    if (obj != null) {
                        if (!ownerUidSnap.isEmpty()) obj.put("ownerUid", ownerUidSnap);
                        EveAdminExamEditorHelper.attachS2CMetadataToDraft(
                                obj, idSnap, ownersSnap, stagedUrlSnap, stagedFileSnap,
                                stagedShaSnap, stagedSizeSnap, stagedDocIdSnap, stagedCapSnap,
                                stagedVerSnap, papersSnap, subjectsSnap);
                        obj.put("stagedOfficialSyllabusUrl", stagedOfficialUrlSnap);
                        obj.put("stagedSourceKind", stagedSourceKindSnap);
                        if (stagedCredsSnap != null) {
                            obj.put("stagedExtractedCredentials", stagedCredsSnap.toJson());
                        }
                        if (!stagedConflictsSnap.isEmpty()) {
                            JSONArray cArr = new JSONArray();
                            for (String conflict : stagedConflictsSnap) {
                                cArr.put(conflict);
                            }
                            obj.put("stagedCredentialConflicts", cArr);
                        }
                        rawJson = obj.toString();
                    }
                    if (writeSeq < draftMutationSeq.get()) return;
                    EveStorage.getInstance(account).saveExamEditorDraft(draftKey, rawJson);
                } catch (Throwable ignored) {
                    FileLog.e("EveAdminExamEditor: failed to persist draft", ignored);
                }
            });
        } catch (Throwable ignored) {
            FileLog.e("EveAdminExamEditor: failed to persist draft", ignored);
        }
    }

    private void clearSavedDraftSafely() {
        if (ApplicationLoader.applicationContext == null) return;
        final String draftKey = currentDraftKey();
        final int account = UserConfig.selectedAccount;
        // Ordering barrier: any earlier queued persistDraftSafely() with smaller seq is dropped.
        draftMutationSeq.incrementAndGet();
        Utilities.globalQueue.postRunnable(() -> {
            try {
                EveStorage.getInstance(account).clearExamEditorDraft(draftKey);
            } catch (Throwable ignored) {
                FileLog.e("EveAdminExamEditor: failed to clear draft", ignored);
            }
        });
    }

    private void maybeOfferDraftRestore() {
        if (draftPromptChecked || getParentActivity() == null || ApplicationLoader.applicationContext == null) return;
        draftPromptChecked = true;
        final String draftKey = currentDraftKey();
        final EveAdminExamEditorHelper.CallbackSnapshot draftSnap = captureCallbackSnapshot(stagedPdfSeq);
        final int account = draftSnap.accountSlot;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                String raw = EveStorage.getInstance(account).loadExamEditorDraft(draftKey);
                final JSONObject draft = EveAdminExamEditorHelper.parseDraftJson(raw);
                if (draft == null) return;
                final String dName = draft.optString("name", "").trim();
                if (dName.isEmpty() && mode != MODE_EDIT_EXAM) return;
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCallbackSnapshotStale(draftSnap, stagedPdfSeq)) {
                        return;
                    }
                    Activity act = getParentActivity();
                    if (act == null) return;
                            new AlertDialog.Builder(act, getResourceProvider())
                            .setTitle("Resume Unsaved Draft?")
                            .setMessage("You have an unsaved local exam draft" + (dName.isEmpty() ? "." : (" for \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(dName) + "\".")))
                            .setNegativeButton("Discard", (d, w) -> {
                                if (!isCallbackSnapshotStale(draftSnap, stagedPdfSeq)) {
                                    clearSavedDraftSafely();
                                }
                            })
                            .setPositiveButton("Resume", (d, w) -> {
                                if (!isCallbackSnapshotStale(draftSnap, stagedPdfSeq)) {
                                    applyDraftJson(draft);
                                }
                            })
                            .show();
                });
            } catch (Throwable ignored) {
                FileLog.e("EveAdminExamEditor: failed to load draft off main thread", ignored);
            }
        });
    }

    private void applyDraftJson(@NonNull JSONObject draft) {
        // R19: Verify owner compatibility BEFORE restoring ANY draft field (not only staged attachment).
        String draftOwnerUid = draft.optString("ownerUid", "").trim();
        String currentOwnerUid = resolveCurrentOwnerUid().trim();
        if (!draftOwnerUid.isEmpty() && !draftOwnerUid.equals(currentOwnerUid)) {
            if (BulletinFactory.canShowBulletin(this)) {
                BulletinFactory.of(this).createErrorBulletin("Draft belongs to a different account and was not restored.").show();
            }
            return;
        }
        suppressDraftSave = true;
        try {
            if (nameInput != null) nameInput.setText(draft.optString("name", initialName));
            if (categoryInput != null) categoryInput.setText(draft.optString("category", initialCategory));
            if (minutesInput != null) minutesInput.setText(draft.optString("minutes", initialMinutes));
            if (countInput != null) countInput.setText(draft.optString("questionCount", initialCount));
            if (totalMarksInput != null) totalMarksInput.setText(draft.optString("totalMarks", initialTotalMarks));

            String wp = draft.has("wrongPenalty") ? draft.optString("wrongPenalty", "") : initialNeg;
            if (EveAdminExamEditorHelper.isUnresolvedPenalty(wp)) {
                negativeMarkUnresolved = true;
                customNegVisible = false;
                selectedNeg = "";
                if (customNegInput != null) customNegInput.setText("");
                if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
            } else if (isPresetValue(NEG_PRESETS, wp)) {
                negativeMarkUnresolved = false;
                customNegVisible = false;
                selectedNeg = wp;
                if (customNegInput != null) customNegInput.setText("");
                if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
            } else {
                negativeMarkUnresolved = false;
                customNegVisible = true;
                selectedNeg = wp;
                if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
                if (customNegInput != null) customNegInput.setText(wp);
            }

            omrFifthOptionEnabled = draft.optBoolean("omrFifth", omrFifthOptionEnabled);
            if (omrToggleCell != null) omrToggleCell.setChecked(omrFifthOptionEnabled);
            if (omrContainer != null) omrContainer.setVisibility(omrFifthOptionEnabled ? View.VISIBLE : View.GONE);

            String bp = draft.optString("blankPenalty", initialBlank);
            if (isPresetValue(BLANK_PRESETS, bp)) {
                customBlankVisible = false;
                selectedBlank = bp;
                if (customBlankOutline != null) customBlankOutline.setVisibility(View.GONE);
            } else {
                customBlankVisible = true;
                if (customBlankOutline != null) customBlankOutline.setVisibility(View.VISIBLE);
                if (customBlankInput != null) customBlankInput.setText(bp);
            }
            if (disqualifyPctInput != null) disqualifyPctInput.setText(draft.optString("disqualifyBlankPct", initialDisqualifyPct));
            if (extraMinutesInput != null) extraMinutesInput.setText(draft.optString("extraMinutesForE", initialExtraMinE));

            selectedPublishMode = draft.optString("publishMode", selectedPublishMode);
            selectedLanguage = draft.optString("aiLanguage", selectedLanguage);
            if (syllabusUrlInput != null) syllabusUrlInput.setText(draft.optString("syllabusUrl", ""));
            if (syllabusOutlineInput != null) syllabusOutlineInput.setText(draft.optString("syllabusOutline", ""));
            targetExamDate = draft.optString("targetExamDate", "");
            accessRule = draft.optString("accessRule", accessRule);
            if (freeLimitInput != null) freeLimitInput.setText(draft.optString("freeMockLimit", initialFreeLimit));
            enableFullTests = draft.optBoolean("enableFull", true);
            enableTopicTests = draft.optBoolean("enableTopic", true);
            enablePyqTests = draft.optBoolean("enablePyq", true);
            enableLeaderboard = draft.optBoolean("enableLeaderboard", true);
            cutoffMode = draft.optString("cutoffMode", cutoffMode);
            initialMinSample = draft.optString("autoCutoffMinSample", initialMinSample);
            if (minSampleInput != null) minSampleInput.setText(initialMinSample);
            initialOfficialYear = draft.optString("officialCutoffYear", "");
            if (officialYearInput != null) officialYearInput.setText(initialOfficialYear);

            Map<String, String> manMap = EveAdminExamEditorHelper.jsonToStringMap(draft.optJSONObject("rawManualCutoffs"));
            Map<String, String> offMap = EveAdminExamEditorHelper.jsonToStringMap(draft.optJSONObject("rawOfficialCutoffs"));
            for (String k : manMap.keySet()) {
                if (!containsCategoryIgnoreCase(cutoffCategories, k)) cutoffCategories.add(k);
            }
            for (String k : offMap.keySet()) {
                if (!containsCategoryIgnoreCase(cutoffCategories, k)) cutoffCategories.add(k);
            }
            if (cutoffsCard != null && officialCutoffsCard != null) {
                Context ctx = cutoffsCard.getContext();
                Theme.ResourcesProvider rp = getResourceProvider();
                rebuildCutoffCardRows(ctx, rp, cutoffsCard, manualCutoffOutlines, manualCutoffInputs, true);
                rebuildCutoffCardRows(ctx, rp, officialCutoffsCard, officialCutoffOutlines, officialCutoffInputs, false);
                for (Map.Entry<String, String> e : manMap.entrySet()) {
                    EditTextBoldCursor et = manualCutoffInputs.get(e.getKey());
                    if (et != null) et.setText(e.getValue());
                }
                for (Map.Entry<String, String> e : offMap.entrySet()) {
                    EditTextBoldCursor et = officialCutoffInputs.get(e.getKey());
                    if (et != null) et.setText(e.getValue());
                }
            }
            if (promptInput != null) promptInput.setText(draft.optString("promptNotes", ""));
            sections.clear();
            sections.addAll(EveAdminModels.ExamSectionItem.parseList(draft.optJSONArray("sections")));
            if (!sections.isEmpty()) expandSections = true;

            // S2C R7: Restore canonical identity, field owners & non-authoritative attachment metadata.
            // Never restore authoritative verified_official badge from local draft without server reconfirmation.
            JSONObject idObj = draft.optJSONObject("canonicalIdentity");
            if (idObj != null) {
                EveAdminModels.SyllabusIdentityRequest restoredId = EveAdminModels.SyllabusIdentityRequest.fromJson(idObj);
                if (!restoredId.boardName.isEmpty()) linkedConductingBoard = restoredId.boardName;
                selectedDepartment = restoredId.department;
                selectedPost = restoredId.post;
                selectedLevel = restoredId.level;
                selectedStage = restoredId.stage;
                selectedPaper = restoredId.paper;
                selectedPaperRole = restoredId.paperRole;
                selectedSubject = restoredId.subject;
                selectedSectionLabel = restoredId.sectionLabel;
                if (restoredId.officialYear >= 1990) selectedOfficialYear = restoredId.officialYear;
                if (!restoredId.syllabusPageRange.isEmpty()) stagedSyllabusPageRange = restoredId.syllabusPageRange;
            }
            Map<String, String> restoredOwners = EveAdminExamEditorHelper.jsonToStringMap(draft.optJSONObject("fieldOwners"));
            if (!restoredOwners.isEmpty()) {
                fieldOwners.clear();
                fieldOwners.putAll(restoredOwners);
            }
            String dStagedUrl = draft.optString("stagedSyllabusUrl", "").trim();
            String currentIdKey = buildCurrentIdentityRequest().buildRequestKey(draft.optString("name", ""), dStagedUrl);
            String draftIdKey = idObj != null
                    ? EveAdminModels.SyllabusIdentityRequest.fromJson(idObj).buildRequestKey(draft.optString("name", ""), dStagedUrl)
                    : "";
            boolean draftOwnerCompatible = EveAdminExamEditorHelper.isDraftAttachmentCompatible(
                    resolveCurrentOwnerUid(),
                    draft.optString("ownerUid", ""),
                    currentIdKey,
                    draftIdKey,
                    false);
            boolean isPendingDraftUrl = dStagedUrl.contains("pending_review_") || dStagedUrl.contains("reviewToken=");
            if (!dStagedUrl.isEmpty() && !isPendingDraftUrl && draftOwnerCompatible) {
                stagedSyllabusUrl = dStagedUrl;
                stagedSyllabusFileName = draft.optString("stagedFileName", "");
                String savedSource = draft.optString("stagedOfficialSyllabusUrl", "").trim();
                String savedSourceKind = draft.optString("stagedSourceKind", "").trim();
                boolean validSavedWebSource = "web_source".equals(savedSourceKind)
                        && savedSource.startsWith("https://")
                        && savedSource.length() <= 2048;
                stagedOfficialSyllabusUrl = (EvePdfHelper.isAllowlistedOfficialUrl(savedSource) || validSavedWebSource)
                        ? savedSource : "";
                stagedSourceKind = validSavedWebSource
                        ? "web_source"
                        : (EvePdfHelper.isAllowlistedOfficialUrl(stagedOfficialSyllabusUrl) ? "official_allowlisted" : "");
                stagedAttachedScopeKey = buildCurrentIdentityRequest().buildRequestKey(currentTargetExamName(), "");
                stagedSyllabusSha256 = draft.optString("stagedSha256", "");
                stagedSyllabusSizeBytes = Math.max(0L, draft.optLong("stagedSizeBytes", 0L));
                stagedDocumentId = draft.optString("stagedDocumentId", "");
                stagedCaptureMethod = draft.optString("stagedCaptureMethod", "");
                stagedExtractedCredentials = EveAdminModels.ExtractedWrittenCredentials.fromJson(
                        draft.optJSONObject("stagedExtractedCredentials"));
                stagedCredentialConflicts.clear();
                JSONArray cArr = draft.optJSONArray("stagedCredentialConflicts");
                if (cArr != null) {
                    for (int i = 0; i < cArr.length(); i++) {
                        String cw = cArr.optString(i, "").trim();
                        if (!cw.isEmpty()) stagedCredentialConflicts.add(cw);
                    }
                }
                if (!stagedCredentialConflicts.isEmpty()) {
                    stagedSyllabusStatusNote = "Review PDF credentials: " + stagedCredentialConflicts.get(0)
                            + (stagedCredentialConflicts.size() > 1 ? " (+" + (stagedCredentialConflicts.size() - 1) + " more)" : "");
                }
                stagedVerificationStatus = "unverified";
                linkedOfficialVerified = false;
                linkedVerificationStatus = "unverified";
            }
            JSONArray pArr = draft.optJSONArray("availablePapers");
            if (pArr != null && pArr.length() > 0) {
                availableDiscoveryPapers.clear();
                for (int i = 0; i < pArr.length(); i++) {
                    String p = pArr.optString(i, "").trim();
                    if (!p.isEmpty()) availableDiscoveryPapers.add(p);
                }
            }
            JSONArray sArr = draft.optJSONArray("availableSubjects");
            if (sArr != null && sArr.length() > 0) {
                availableDiscoverySubjects.clear();
                for (int i = 0; i < sArr.length(); i++) {
                    String s = sArr.optString(i, "").trim();
                    if (!s.isEmpty()) availableDiscoverySubjects.add(s);
                }
            }
        } finally {
            suppressDraftSave = false;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        updateLinkedCredentialBar();
        updateStagedPdfBarUi();
        updateNegChipStyles(rp);
        updateBlankChipStyles(rp);
        refreshAvatarPreview();
        refreshCutoffSanityHint();
        refreshLiveSummary();
        syncDoneButtonState();
        updateList();
    }

    private Map<String, String> collectStringMap(@NonNull Map<String, EditTextBoldCursor> inputs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (Map.Entry<String, EditTextBoldCursor> e : inputs.entrySet()) {
            map.put(e.getKey(), textOr(e.getValue(), ""));
        }
        return map;
    }

    public boolean saveExam() {
        if (saving || nameInput == null) {
            return false;
        }
        String name = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
        String minutesRaw = textOr(minutesInput, "");
        String countRaw = textOr(countInput, "");
        String totalMarksRaw = textOr(totalMarksInput, countRaw);
        String wrongRaw = customNegVisible ? textOr(customNegInput, "") : selectedNeg;
        String blankRaw = customBlankVisible ? textOr(customBlankInput, "") : selectedBlank;
        String dqPctRaw = textOr(disqualifyPctInput, "10");
        String extraMinRaw = textOr(extraMinutesInput, "0");
        String freeLimitRaw = textOr(freeLimitInput, "0");
        String minSampleRaw = textOr(minSampleInput, initialMinSample);
        String officialYearRaw = textOr(officialYearInput, initialOfficialYear);

        Map<String, String> rawManualCutoffs = collectStringMap(manualCutoffInputs);
        Map<String, String> rawOfficialCutoffs = collectStringMap(officialCutoffInputs);

        EveAdminExamEditorHelper.Pack5AValidation validation = EveAdminExamEditorHelper.validatePack5AForm(
                name, minutesRaw, countRaw, totalMarksRaw, wrongRaw,
                omrFifthOptionEnabled, blankRaw, dqPctRaw, extraMinRaw,
                sections, accessRule, freeLimitRaw, targetExamDate,
                cutoffMode, minSampleRaw, rawManualCutoffs,
                officialYearRaw, rawOfficialCutoffs, activeBundleSubExams.size());
        if (negativeMarkUnresolved || EveAdminExamEditorHelper.isUnresolvedPenalty(wrongRaw)) {
            validation.wrongPenaltyError = "Select negative marking (use 0 explicitly if there is none).";
        }

        setFieldError(nameOutline, nameErrorView, validation.nameError);
        setFieldError(minutesOutline, minutesErrorView, validation.minutesError);
        setFieldError(countOutline, countErrorView, validation.countError);
        setFieldError(totalMarksOutline, totalMarksErrorView, validation.totalMarksError);
        setFieldError(customNegOutline, negErrorView, validation.wrongPenaltyError);

        String omrErr = !validation.blankPenaltyError.isEmpty()
                ? validation.blankPenaltyError
                : (!validation.disqualifyPctError.isEmpty() ? validation.disqualifyPctError : validation.extraMinutesError);
        setFieldError(null, omrErrorView, omrErr);
        setFieldError(null, cutoffErrorView, validation.cutoffError);
        setFieldError(null, officialCutoffErrorView, validation.officialCutoffError);

        if (!validation.isValid()) {
            if (BulletinFactory.canShowBulletin(this)) {
                BulletinFactory.of(this).createErrorBulletin(validation.firstSummary()).show();
            }
            return false;
        }

        // R13: Never silently save an exam while AI lookup or official PDF staging is still in flight.
        boolean hasExistingPdf = !initialSyllabusFileName.isEmpty() && !clearPendingSyllabus;
        if (EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(
                stagingSyllabusBusy, aiLookupInFlight, !stagedSyllabusUrl.isEmpty(), hasExistingPdf)
                == EveExamDiscoveryCoordinator.SaveDiscoveryDecision.WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT
                && getParentActivity() != null) {
            new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                    .setTitle("Official Discovery In Progress")
                    .setMessage("Official syllabus lookup or PDF staging is still running. Waiting preserves the verified attachment.")
                    .setNegativeButton("Keep Waiting", null)
                    .setNeutralButton("Save as Draft", (d, w) -> {
                        selectedPublishMode = "draft";
                        executeSaveConfirmed();
                    })
                    .setPositiveButton("Save Without Attachment", (d, w) -> executeSaveConfirmed())
                    .show();
            return true;
        }

        // Option A Soft Publish Readiness Warning before saving Live without syllabus/live tests
        int existingLiveCount = (mode == MODE_EDIT_EXAM && existing != null) ? Math.max(0, existing.liveTestCount) : 0;
        boolean hasPendingPdf = !stagedSyllabusUrl.isEmpty()
                || (!initialSyllabusFileName.isEmpty() && !clearPendingSyllabus);
        String softWarning = EveAdminExamEditorHelper.buildSoftPublishWarning(
                selectedPublishMode,
                textOr(syllabusUrlInput, ""),
                initialSyllabusFileName,
                hasPendingPdf,
                existingLiveCount,
                activeBundleSubExams.size());

        if (!softWarning.isEmpty() && getParentActivity() != null) {
            new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                    .setTitle("Publish Readiness Check")
                    .setMessage(softWarning)
                    .setNegativeButton("Keep Editing", null)
                    .setNeutralButton("Save as Draft", (d, w) -> {
                        selectedPublishMode = "draft";
                        executeSaveConfirmed();
                    })
                    .setPositiveButton("Publish Anyway", (d, w) -> executeSaveConfirmed())
                    .show();
            return true;
        }

        executeSaveConfirmed();
        return true;
    }

    private void executeSaveConfirmed() {
        String name = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
        int minutes = Integer.parseInt(textOr(minutesInput, "60"));
        int qCount = Integer.parseInt(textOr(countInput, "25"));
        String wrongRaw = customNegVisible ? textOr(customNegInput, "") : selectedNeg;
        String blankRaw = customBlankVisible ? textOr(customBlankInput, "0") : selectedBlank;
        if (EveAdminExamEditorHelper.isUnresolvedPenalty(wrongRaw)) {
            setFieldError(customNegOutline, negErrorView, "Select negative marking (use 0 explicitly if there is none).");
            return;
        }

        EveAdminModels.MarkingRules rawRules = EveAdminExamEditorHelper.buildMarkingRules(
                qCount,
                textOr(totalMarksInput, String.valueOf(qCount)),
                wrongRaw,
                omrFifthOptionEnabled,
                "0",
                blankRaw,
                textOr(disqualifyPctInput, "10"),
                textOr(extraMinutesInput, "0"));
        final EveAdminModels.MarkingRules rules = !linkedOfficialName.isEmpty()
                ? rawRules.withOfficialCredentials(
                        linkedOfficialName, linkedConductingBoard, true, linkedOfficialVerified)
                : rawRules;

        String category = categoryInput != null
                ? (categoryInput.getText() != null ? categoryInput.getText().toString().trim() : "")
                : initialCategory;
        String syllabusUrl = textOr(syllabusUrlInput, "");
        final String syllabusOutline = textOr(syllabusOutlineInput, "");
        String prompt = promptInput != null ? textOr(promptInput, "") : "";
        int freeLimit = parseBoundedPositive(textOr(freeLimitInput, "0"), 0);
        int minSample = parseBoundedPositive(textOr(minSampleInput, initialMinSample), 30);
        int officialYear = parseBoundedPositive(textOr(officialYearInput, initialOfficialYear), 0);

        Map<String, Double> manualCutoffs = "manual".equals(cutoffMode)
                ? EveAdminExamEditorHelper.buildCutoffMapFromInputs(collectStringMap(manualCutoffInputs))
                : Collections.emptyMap();
        Map<String, Double> officialCutoffs =
                EveAdminExamEditorHelper.buildCutoffMapFromInputs(collectStringMap(officialCutoffInputs));

        String effectiveParentId = "";
        if (mode == MODE_CREATE_SUB_EXAM && parentExam != null) {
            effectiveParentId = parentExam.id;
        } else if (mode == MODE_CLONE_EXAM && existing != null) {
            effectiveParentId = existing.parentExamId.trim();
        } else if (mode == MODE_EDIT_EXAM && existing != null) {
            effectiveParentId = existing.parentExamId.trim();
        }

        final String finalParentId = effectiveParentId;
        final JSONObject payload = EveAdminExamEditorHelper.buildExamPayload(
                name, category, minutes, qCount, rules,
                selectedPublishMode, selectedLanguage, finalParentId, prompt,
                syllabusUrl, syllabusOutline, targetExamDate,
                pendingAvatarRemoved ? "" : avatarEmoji, avatarColor,
                accessRule, freeLimit,
                enableFullTests, enableTopicTests, enablePyqTests, enableLeaderboard,
                cutoffMode, manualCutoffs, officialYear, officialCutoffs, minSample,
                sections, activeBundleSubExams);
        if (!stagedSyllabusUrl.isEmpty() && !clearPendingSyllabus) {
            EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                    payload,
                    stagedSyllabusUrl,
                    stagedSyllabusFileName,
                    stagedSyllabusSizeBytes,
                    stagedSyllabusSha256,
                    !stagedOfficialSyllabusUrl.isEmpty() ? stagedOfficialSyllabusUrl : syllabusUrl);
        }
        if (mode == MODE_EDIT_EXAM && existing != null && (!stagedSyllabusUrl.isEmpty() || clearPendingSyllabus)) {
            try {
                payload.put("expectedSyllabusUrl", existing.syllabusUrl != null ? existing.syllabusUrl : "");
            } catch (JSONException ignored) {
            }
        }
        try {
            if (!linkedConductingBoard.isEmpty()) payload.put("boardName", linkedConductingBoard);
            if (!selectedDepartment.isEmpty()) payload.put("department", selectedDepartment);
            if (!selectedPost.isEmpty()) payload.put("post", selectedPost);
            if (!selectedLevel.isEmpty()) payload.put("level", selectedLevel);
            if (!selectedSubject.isEmpty()) payload.put("subject", selectedSubject);
            if (!selectedPaper.isEmpty()) payload.put("paper", selectedPaper);
            if (!selectedStage.isEmpty()) payload.put("stage", selectedStage);
            if (!selectedPaperRole.isEmpty()) payload.put("paperRole", selectedPaperRole);
            if (!selectedSectionLabel.isEmpty()) payload.put("sectionLabel", selectedSectionLabel);
            if (selectedOfficialYear >= 1990 && !isFieldManual("officialYear")) {
                payload.put("officialYear", selectedOfficialYear);
            }
            if (!stagedSyllabusPageRange.isEmpty()) {
                payload.put("syllabusPageRange", stagedSyllabusPageRange);
            }
        } catch (JSONException ignored) {
        }

        saving = true;
        if (doneButton != null) doneButton.setLoading(true);
        if (fragmentView != null) AndroidUtilities.hideKeyboard(fragmentView);

        final int attemptSeq = ++saveAttemptSeq;
        final EveAdminExamEditorHelper.CallbackSnapshot saveSnap = captureCallbackSnapshot(attemptSeq);
        final AtomicBoolean saveFinished = new AtomicBoolean(false);
        final byte[] avatarBytesSnapshot = pendingAvatarBytes;
        final String avatarMimeSnapshot = pendingAvatarMime;
        final String avatarEmojiDescSnapshot = pendingAvatarEmojiDescriptor;
        final boolean avatarRemovedSnapshot = pendingAvatarRemoved;
        final String syllabusFileNameSnapshot = clearPendingSyllabus ? ""
                : (!stagedSyllabusUrl.isEmpty() ? stagedSyllabusFileName : initialSyllabusFileName);
        final boolean clearSyllabusSnapshot = clearPendingSyllabus;

        cancelSaveTimeout();
        saveTimeoutRunnable = () -> {
            saveTimeoutRunnable = null;
            if (isCallbackSnapshotStale(saveSnap, saveAttemptSeq) || !saveFinished.compareAndSet(false, true)) {
                return;
            }
            resetSaveSpinnerState();
            if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                BulletinFactory.of(EveAdminExamEditorFragment.this)
                        .createErrorBulletin("Saving timed out. Please check your connection and try again.")
                        .show();
            }
        };
        AndroidUtilities.runOnUIThread(saveTimeoutRunnable, 45_000L);

        EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.AdminExamItem savedItem) {
                        if (attemptSeq != saveAttemptSeq || !saveFinished.compareAndSet(false, true)) return;
                        cancelSaveTimeout();
                        if (isCallbackSnapshotStale(saveSnap, saveAttemptSeq)) return;
                        resetSaveSpinnerState();
                        clearSavedDraftSafely();
                        repo.invalidateCache();
                        org.telegram.ui.eve.exams.EveExamRepository.getInstance().loadExams(true);
                        if (onSaved != null) onSaved.run();

                        if (mode == MODE_CREATE_EXAM && activeBundleSubExams.isEmpty()
                                && savedItem != null && getParentActivity() != null) {
                            new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                                    .setTitle("Exam Created")
                                    .setMessage("Would you like to add a Sub-Exam under \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(savedItem.examName) + "\" now?")
                                    .setNegativeButton("Done", (d, w) -> finishFragment())
                                    .setPositiveButton("Add Sub-Exam", (d, w) -> EveAdminUiChrome.safePresentFragment(
                                            EveAdminExamEditorFragment.this,
                                            EveAdminExamEditorFragment.forCreateSubExam(savedItem, onSaved),
                                            true))
                                    .show();
                            return;
                        }

                        if (mode == MODE_CREATE_SUB_EXAM && savedItem != null) {
                            if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                BulletinFactory.of(EveAdminExamEditorFragment.this)
                                        .createSimpleBulletin(R.raw.contact_check, "Sub-exam created!").show();
                            }
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminExamEditorFragment.this,
                                    new EveAdminExamDetailFragment(savedItem, null, onSaved),
                                    true);
                            return;
                        }

                        String doneMsg = mode == MODE_EDIT_EXAM
                                ? "Exam settings saved."
                                : (mode == MODE_CLONE_EXAM ? "Exam cloned." : "Exam created.");
                        EveAdminUiChrome.safeFinishWithBulletin(EveAdminExamEditorFragment.this, doneMsg);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (attemptSeq != saveAttemptSeq || !saveFinished.compareAndSet(false, true)) return;
                        cancelSaveTimeout();
                        if (isCallbackSnapshotStale(saveSnap, saveAttemptSeq)) return;
                        resetSaveSpinnerState();
                        String err = !TextUtils.isEmpty(message) ? message : "Failed to save exam.";
                        if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                            BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(err).show();
                        }
                    }
                };

        repo.runWithAdminToken(cb, token -> {
            final String targetId;
            if (mode == MODE_EDIT_EXAM && existing != null) {
                targetId = existing.id;
                repo.exams.updateExamFullPayload(token, targetId, payload);
            } else {
                JSONObject created = repo.exams.createExamFullPayload(token, payload);
                targetId = created != null ? created.optString("id", "") : "";
            }
            if (!targetId.isEmpty()) {
                if (avatarRemovedSnapshot) {
                    repo.exams.deleteExamAvatar(token, targetId);
                } else if (avatarBytesSnapshot != null && avatarBytesSnapshot.length > 0) {
                    byte[] optimizedBytes = compressAvatarBytesIfNeeded(avatarBytesSnapshot, avatarMimeSnapshot);
                    repo.exams.uploadExamAvatarImage(
                            token,
                            targetId,
                            optimizedBytes,
                            avatarMimeSnapshot,
                            avatarEmojiDescSnapshot);
                }
                if (clearSyllabusSnapshot) {
                    repo.exams.removeSyllabus(token, targetId);
                }
            }
            EveAdminModels.AdminExamItem item = !targetId.isEmpty()
                    ? new EveAdminModels.AdminExamItem(
                            targetId, name, category, minutes, qCount, "Mock 1",
                            rules.wrongPenaltyText, selectedPublishMode, prompt, finalParentId,
                            syllabusFileNameSnapshot, syllabusUrl, avatarUrl, avatarUrl, avatarEmoji, avatarColor)
                            .withPack5AConfig(accessRule, freeLimit, targetExamDate,
                                    enableFullTests, enableTopicTests, enablePyqTests, enableLeaderboard,
                                    cutoffMode, officialYear, officialCutoffs, minSample,
                                    rules, sections, syllabusOutline)
                    : null;
            repo.postSuccess(cb, item);
        });
    }

    private void cancelSaveTimeout() {
        if (saveTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(saveTimeoutRunnable);
            saveTimeoutRunnable = null;
        }
    }

    private void resetSaveSpinnerState() {
        saving = false;
        if (doneButton != null) {
            doneButton.setLoading(false);
        }
    }

    /**
     * Preserved 7-arg signature for backward-compatible validation callers & unit tests.
     */
    @NonNull
    public static ExamFormValidation validateExamForm(
            @Nullable String name,
            @Nullable String minutesRaw,
            @Nullable String countRaw,
            boolean customNegSelected,
            @Nullable String negRaw,
            boolean manualCutoffSelected,
            @Nullable String[] rawCutoffValues) {
        ExamFormValidation errs = new ExamFormValidation();
        String trimmedName = name != null ? name.trim() : "";
        if (trimmedName.isEmpty()) {
            errs.nameError = "Exam name cannot be empty.";
        }
        try {
            int mins = Integer.parseInt(minutesRaw != null ? minutesRaw.trim() : "");
            if (mins < 1 || mins > 600) {
                errs.minutesError = "Time limit must be between 1 and 600 minutes.";
            }
        } catch (NumberFormatException ex) {
            errs.minutesError = "Enter a valid time limit (1\u2013600 minutes).";
        }
        try {
            int cnt = Integer.parseInt(countRaw != null ? countRaw.trim() : "");
            if (cnt < 1 || cnt > 200) {
                errs.countError = "Questions per test must be between 1 and 200.";
            }
        } catch (NumberFormatException ex) {
            errs.countError = "Enter a valid question count (1\u2013200).";
        }
        if (customNegSelected && (negRaw == null || negRaw.trim().isEmpty())) {
            errs.negError = "Enter a custom negative mark (e.g. 0.25 or 1/4).";
        }
        if (manualCutoffSelected && rawCutoffValues != null) {
            for (int i = 0; i < Math.min(CUTOFF_CATS.length, rawCutoffValues.length); i++) {
                String v = rawCutoffValues[i] != null ? rawCutoffValues[i].trim() : "";
                if (v.isEmpty()) continue;
                try {
                    double d = Double.parseDouble(v);
                    if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0) {
                        errs.cutoffError = CUTOFF_CATS[i] + " cutoff must be 0 or higher.";
                        break;
                    }
                } catch (NumberFormatException ex) {
                    errs.cutoffError = CUTOFF_CATS[i] + " cutoff must be a valid number.";
                    break;
                }
            }
        }
        return errs;
    }

    public static Map<String, Double> buildCutoffOverrideMap(
            boolean manualOverrideEnabled,
            String[] categories,
            String[] rawValues) {
        Map<String, Double> map = new LinkedHashMap<>();
        if (!manualOverrideEnabled || categories == null || rawValues == null) {
            return map;
        }
        int len = Math.min(categories.length, rawValues.length);
        for (int i = 0; i < len; i++) {
            String rawCut = rawValues[i] != null ? rawValues[i].trim() : "";
            if (rawCut.isEmpty()) continue;
            try {
                double val = Double.parseDouble(rawCut);
                if (!Double.isNaN(val) && !Double.isInfinite(val) && val >= 0.0) {
                    map.put(categories[i], val);
                }
            } catch (NumberFormatException ignored) {
                // Benign fallback: skip non-numeric cutoff input.
            }
        }
        return map;
    }

    static String formatAccessRuleLabel(@Nullable String rule) {
        if ("premium".equalsIgnoreCase(rule)) return "Premium Only";
        if ("first_n_free".equalsIgnoreCase(rule)) return "First N Mocks Free";
        return "Free for All";
    }

    static String formatCutoffModeLabel(@Nullable String mode) {
        if ("manual".equalsIgnoreCase(mode)) return "Manual";
        if ("auto".equalsIgnoreCase(mode)) return "Smart Auto";
        return "Off";
    }

    static String formatCutoffModeSubtitle(@Nullable String mode) {
        if ("manual".equalsIgnoreCase(mode)) return "Using manual category score cutoffs";
        if ("auto".equalsIgnoreCase(mode)) return "Smart Auto (shows Estimated & min sample threshold)";
        return "No target cutoff bar enabled";
    }

    static String formatLanguagePickerLabel(String aiLanguage) {
        String clean = aiLanguage != null ? aiLanguage.trim().toLowerCase(Locale.US) : "";
        if ("hindi".equals(clean)) return "Hindi Only";
        if ("english".equals(clean)) return "English Only";
        return "Bilingual (EN + HI)";
    }

    private static String textOr(@Nullable EditText et, String fallback) {
        if (et == null || et.getText() == null) return fallback;
        String val = et.getText().toString().trim();
        return val.isEmpty() ? fallback : val;
    }
}
