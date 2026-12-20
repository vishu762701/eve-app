package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RoundRectShape;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.PhotoViewer;
import org.telegram.ui.Cells.BaseCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ButtonBounce;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RadioButton;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Interactive server-backed MCQ player inside Telegram's BaseFragment architecture.
 * Provides a focused Telegram ActionBar with compact circular countdown timer,
 * 52dp horizontal question palette strip, full-width swipeable question pages with
 * per-question timer/bookmark/report controls, 4 spacious radio option tiles,
 * a 2x2 bottom action bar, and mid-test bilingual (EN <-> HI) switching.
 */
public class EveTestPlayerFragment extends BaseFragment {

    private static final String PREFS_DRAFTS = "eve_test_drafts";
    private static final String PAYLOAD_REFRESH = "refresh";
    private static final int ID_TOGGLE_LANG = 1;
    private static final String[] OPTION_LETTERS = new String[] { "A", "B", "C", "D" };
    private static final String[] OPTION_LETTERS_OMR = new String[] { "A", "B", "C", "D", "E" };

    public enum PaletteState {
        UNVISITED,
        ANSWERED,
        MARKED,
        ANSWERED_AND_MARKED
    }

    public enum DetailedPaletteState {
        UNATTEMPTED,
        VISITED,
        ANSWERED,
        MARKED,
        ANSWERED_AND_MARKED
    }

    public static PaletteState resolvePaletteState(boolean answered, boolean marked) {
        if (answered && marked) {
            return PaletteState.ANSWERED_AND_MARKED;
        }
        if (marked) {
            return PaletteState.MARKED;
        }
        if (answered) {
            return PaletteState.ANSWERED;
        }
        return PaletteState.UNVISITED;
    }

    public static DetailedPaletteState resolveDetailedPaletteState(boolean answered, boolean marked, boolean visited) {
        if (answered && marked) {
            return DetailedPaletteState.ANSWERED_AND_MARKED;
        }
        if (marked) {
            return DetailedPaletteState.MARKED;
        }
        if (answered) {
            return DetailedPaletteState.ANSWERED;
        }
        return visited ? DetailedPaletteState.VISITED : DetailedPaletteState.UNATTEMPTED;
    }

    public static boolean isLowTimeWarning(int secondsLeft, int timeLimitSeconds) {
        return timeLimitSeconds > 0 && secondsLeft <= 120;
    }

    @NonNull
    public static String formatCountdownTime(int secondsLeft) {
        int safe = Math.max(0, secondsLeft);
        int hrs = safe / 3600;
        int mins = (safe % 3600) / 60;
        int secs = safe % 60;
        if (hrs > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs);
        }
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    @NonNull
    public static String formatPerQuestionTime(int totalSeconds) {
        int safe = Math.max(0, totalSeconds);
        int mins = safe / 60;
        int secs = safe % 60;
        return String.format(Locale.US, "%d:%02d", mins, secs);
    }

    public static String validateStartupSession(String attemptKey, EveExamModels.StartAttemptResult res, String error) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return "Invalid mock test identifier. Please go back and try again.";
        }
        if (error != null && !error.trim().isEmpty()) {
            return error.trim();
        }
        if (res == null) {
            return "Could not initialize test session.";
        }
        if (res.alreadySubmitted) {
            if (res.completedAttemptId != null && !res.completedAttemptId.trim().isEmpty()) {
                return "ALREADY_SUBMITTED";
            }
            return "This attempt was already submitted, but the result reference is missing.";
        }
        if (res.questions == null || res.questions.isEmpty()) {
            return "No questions are available in this test yet.";
        }
        return "";
    }

    private final EveExamModels.ExamSummary exam;
    private final EveExamModels.GeneratedTestSummary test;
    private final String attemptKey;

    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private final Map<String, String> selectedAnswers = new HashMap<>();
    private final Set<String> markedForReview = new HashSet<>();
    private final Set<String> bookmarkedIds = new HashSet<>();
    private final Set<String> visitedIds = new HashSet<>();
    private final Map<String, Integer> perQuestionSeconds = new HashMap<>();
    private final Map<String, Set<String>> eliminatedOptions = new HashMap<>();
    private final Map<String, String> firstSelectedAnswers = new HashMap<>();
    private final Map<String, EveExamModels.TutorCheckResult> tutorResults = new HashMap<>();
    private final Set<String> tutorInFlight = new HashSet<>();
    private static final ExecutorService DIAGRAM_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EveDiagramLoader");
        t.setDaemon(true);
        return t;
    });

    private List<EveExamModels.TestQuestion> allQuestions = new ArrayList<>();
    private List<Integer> filteredIndices = new ArrayList<>();
    private List<String> sections = new ArrayList<>();
    private String selectedSection = "";

    private String clientAttemptId = "";
    private int currentQuestionIdx = 0;
    private int savedFurthestGlobalIdx = 0;
    private int furthestRevealedPos = 0;
    private int pendingRevealAnimatePos = -1;
    private int timeLimitSeconds = 0;
    private int remainingSeconds = 0;
    private long timerAnchorElapsedMs = 0L;
    private long questionShownElapsedMs = 0L;
    private boolean preferHindi = true;
    private boolean omrFifthOptionEnabled = false;
    private double disqualifyBlankPct = 10.0;
    private String blankPenaltyText = "0";

    public static boolean resolveDefaultPreferHindi(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable String attemptKey) {
        try {
            return "hindi".equals(EveExamRepository.getInstance().resolveInitialLanguageForExam(exam, attemptKey));
        } catch (Throwable ignored) {
            return exam == null || exam.isHindiOnly() || exam.isBilingual();
        }
    }

    private static volatile EveTestPlayerFragment activePlayerInstance;

    public static boolean hasActiveAttemptInProgress() {
        EveTestPlayerFragment active = activePlayerInstance;
        return active != null && !active.destroyed && !active.finishedAttempt && !active.allQuestions.isEmpty();
    }

    public boolean isAttemptFinished() {
        return destroyed || finishedAttempt;
    }

    public boolean isAttemptActive() {
        return !destroyed && !finishedAttempt && !allQuestions.isEmpty();
    }

    private boolean submitting = false;
    private boolean pendingOfflineSubmit = false;
    private boolean mistakeDrillMode = false;
    private boolean tutorMode = false;
    private boolean offlineAttemptMode = false;
    private String drillTitle = "";
    private final List<EveExamModels.MistakeDrillItem> drillItems = new ArrayList<>();
    private final Map<String, EveExamModels.MistakeDrillItem> drillItemById = new HashMap<>();
    private ImageView paletteSheetBtn;
    private boolean finishedAttempt = false;
    private volatile boolean destroyed = false;
    private int navBarHeight = 0;
    private int programmaticTargetFilteredPos = -1;

    private SizeNotifierFrameLayout rootFrame;
    private LinearLayout mainColumn;
    private RadialProgressView loadingBar;
    private TextView statusMessageView;
    private LinearLayout errorCard;
    private TextView errorTitleView;
    private TextView errorBodyView;
    private TextView errorRetryBtn;
    private TextView errorBackBtn;
    private LinearLayout contentContainer;
    private TextView offlineBanner;
    private FrameLayout paletteStripContainer;
    private RecyclerListView inlinePaletteView;
    private PaletteAdapter inlinePaletteAdapter;
    private HorizontalScrollView sectionStripScroll;
    private LinearLayout sectionStripLayout;
    private View sectionDivider;
    private RecyclerListView questionPager;
    private LinearLayoutManager questionPagerLayoutManager;
    private PagerSnapHelper questionSnapHelper;
    private QuestionPagerAdapter questionPagerAdapter;
    private View footerDivider;
    private LinearLayout footerBar;
    private TextView reviewBtn;
    private TextView clearBtn;
    private TextView prevBtn;
    private TextView nextBtn;

    private LinearLayout timerContainer;
    private CircularTimerView circularTimerView;
    private TextView timerReadoutView;
    private ActionBarMenuItem langMenuItem;

    private final Runnable timerRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            if (!finishedAttempt && !submitting) {
                if (timeLimitSeconds > 0 && timerAnchorElapsedMs > 0L) {
                    int left = computeSecondsLeft();
                    updateTimerPill(left);
                    if (left <= 0) {
                        performSubmit(true);
                        return;
                    }
                }
                updateVisiblePageTimer();
            }
            timerHandler.postDelayed(this, 1000L);
        }
    };

    public EveTestPlayerFragment() {
        this(null, null);
    }

    public EveTestPlayerFragment(@Nullable Bundle args) {
        super(args);
        this.exam = null;
        this.test = null;
        String argExamId = args != null ? args.getString("examId", "") : "";
        String argTestId = args != null ? args.getString("testId", "") : "";
        this.attemptKey = EveExamModels.buildAttemptKey(argExamId, argTestId);
        this.preferHindi = resolveDefaultPreferHindi(null, this.attemptKey);
    }

    public EveTestPlayerFragment(@Nullable EveExamModels.ExamSummary exam, @Nullable EveExamModels.GeneratedTestSummary test) {
        this(exam, test, resolveDefaultPreferHindi(
                exam,
                EveExamModels.buildAttemptKey(
                        exam != null ? exam.id : (test != null ? test.examId : ""),
                        test != null ? test.id : "")));
    }

    public static EveTestPlayerFragment forMistakeDrill(
            @NonNull List<EveExamModels.MistakeDrillItem> items,
            @NonNull String title,
            boolean initialPreferHindi) {
        EveTestPlayerFragment frag = new EveTestPlayerFragment(null, null, initialPreferHindi);
        frag.mistakeDrillMode = true;
        frag.drillTitle = title != null ? title.trim() : "";
        int cap = Math.min(25, items.size());
        for (int i = 0; i < cap; i++) {
            EveExamModels.MistakeDrillItem it = items.get(i);
            if (it != null && it.question != null) {
                frag.drillItems.add(it);
                frag.drillItemById.put(it.question.id, it);
            }
        }
        return frag;
    }

    public EveTestPlayerFragment(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            boolean initialPreferHindi) {
        this(exam, test, initialPreferHindi, false);
    }

    public EveTestPlayerFragment(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            boolean initialPreferHindi,
            boolean initialTutorMode) {
        this.exam = exam;
        this.test = test;
        this.preferHindi = (exam != null && exam.isHindiOnly()) ? true : initialPreferHindi;
        this.tutorMode = initialTutorMode && test != null && (test.isTopicWise() || test.isPyq());
        this.attemptKey = EveExamModels.buildAttemptKey(
                exam != null ? exam.id : (test != null ? test.examId : ""),
                test != null ? test.id : ""
        );
    }

    @Override
    protected boolean useSimpleActionBar() {
        return false;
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
    public boolean isLightStatusBar() {
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider());
        return ColorUtils.calculateLuminance(bg) > 0.7f;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return finishedAttempt || allQuestions.isEmpty();
    }

    @NonNull
    public static String resolveSafeTitle(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test) {
        if (test != null && !TextUtils.isEmpty(test.getDisplayTitle())) {
            return test.getDisplayTitle();
        }
        if (exam != null && !TextUtils.isEmpty(exam.examName)) {
            return exam.examName;
        }
        return "Mock Test";
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        if (context == null) {
            return null;
        }
        try {
            return createPlayerViewInternal(context);
        } catch (Throwable err) {
            FileLog.e("EveTestPlayerFragment createView crash guarded", err);
            return createCrashFallbackView(context, err);
        }
    }

    private View createCrashFallbackView(Context context, Throwable err) {
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout fallback = new LinearLayout(context);
        fallback.setOrientation(LinearLayout.VERTICAL);
        fallback.setGravity(Gravity.CENTER);
        fallback.setPadding(dp(24), dp(24), dp(24), dp(24));
        fallback.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));

        TextView title = new TextView(context);
        title.setText("Unable to open mock test");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        title.setGravity(Gravity.CENTER);
        fallback.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView msg = new TextView(context);
        String errMsg = err != null && !TextUtils.isEmpty(err.getMessage()) ? err.getMessage() : "Unexpected startup error while preparing test view.";
        msg.setText(errMsg);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        msg.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        msg.setGravity(Gravity.CENTER);
        fallback.addView(msg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 18));

        TextView retryBtn = createActionButton(context, "Retry");
        styleActionButton(retryBtn, true, false);
        retryBtn.setOnClickListener(v -> {
            if (getParentActivity() != null) {
                try {
                    View rebuilt = createPlayerViewInternal(getParentActivity());
                    if (rebuilt != null && getParentLayout() != null) {
                        org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(
                                EveTestPlayerFragment.this, new EveTestPlayerFragment(exam, test, preferHindi), true);
                    }
                } catch (Throwable t) {
                    FileLog.e("EveTestPlayerFragment fallback retry failed", t);
                }
            }
        });
        fallback.addView(retryBtn, LayoutHelper.createLinear(180, 44, 0, 0, 0, 10));

        TextView backBtn = createActionButton(context, "Go Back");
        styleActionButton(backBtn, false, false);
        backBtn.setOnClickListener(v -> finishFragment());
        fallback.addView(backBtn, LayoutHelper.createLinear(180, 44));
        fragmentView = fallback;
        return fallback;
    }

    private View createPlayerViewInternal(Context context) {
        String title = resolveSafeTitle(exam, test);
        Theme.ResourcesProvider rp = getResourceProvider();

        rootFrame = new SizeNotifierFrameLayout(context) {
            @Override
            protected void dispatchDraw(Canvas canvas) {
                super.dispatchDraw(canvas);
                if (navBarHeight > 0) {
                    AndroidUtilities.drawNavigationBarProtection(
                            canvas, this, Theme.getColor(Theme.key_windowBackgroundWhite, rp), navBarHeight);
                }
            }

            @Override
            public void updateColors() {
                super.updateColors();
                applyThemeColors();
            }
        };

        mainColumn = new LinearLayout(context);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        rootFrame.addView(mainColumn, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        loadingBar = new RadialProgressView(context, rp);
        loadingBar.setSize(dp(36));
        mainColumn.addView(loadingBar, LayoutHelper.createLinear(44, 44, Gravity.CENTER_HORIZONTAL, 0, 56, 0, 12));

        statusMessageView = new TextView(context);
        statusMessageView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        statusMessageView.setGravity(Gravity.CENTER);
        statusMessageView.setPadding(dp(24), dp(8), dp(24), dp(12));
        mainColumn.addView(statusMessageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        errorCard = new LinearLayout(context);
        errorCard.setOrientation(LinearLayout.VERTICAL);
        errorCard.setGravity(Gravity.CENTER_HORIZONTAL);
        errorCard.setPadding(dp(20), dp(22), dp(20), dp(22));
        errorCard.setVisibility(View.GONE);
        mainColumn.addView(errorCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 20, 16, 0));

        errorTitleView = new TextView(context);
        errorTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        errorTitleView.setTypeface(AndroidUtilities.bold());
        errorTitleView.setGravity(Gravity.CENTER);
        errorCard.addView(errorTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        errorBodyView = new TextView(context);
        errorBodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        errorBodyView.setGravity(Gravity.CENTER);
        errorBodyView.setLineSpacing(dp(3), 1f);
        errorCard.addView(errorBodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 18));

        LinearLayout errorActions = new LinearLayout(context);
        errorActions.setOrientation(LinearLayout.HORIZONTAL);
        errorActions.setGravity(Gravity.CENTER);
        errorCard.addView(errorActions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        errorRetryBtn = createActionButton(context, "Retry");
        errorRetryBtn.setOnClickListener(v -> startTestSession());
        errorActions.addView(errorRetryBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 8, 0));

        errorBackBtn = createActionButton(context, "Go Back");
        errorBackBtn.setOnClickListener(v -> finishFragment());
        errorActions.addView(errorBackBtn, LayoutHelper.createLinear(0, 44, 1f, 8, 0, 0, 0));

        contentContainer = new LinearLayout(context);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setVisibility(View.GONE);
        mainColumn.addView(contentContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        offlineBanner = new TextView(context);
        offlineBanner.setText("Offline mode \u2022 Answers saved locally");
        offlineBanner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        offlineBanner.setTypeface(AndroidUtilities.bold());
        offlineBanner.setGravity(Gravity.CENTER);
        offlineBanner.setPadding(dp(16), dp(8), dp(16), dp(8));
        offlineBanner.setVisibility(View.GONE);
        offlineBanner.setOnClickListener(v -> {
            if (pendingOfflineSubmit && !submitting && !finishedAttempt) {
                performSubmit(false);
            }
        });
        contentContainer.addView(offlineBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        paletteStripContainer = new FrameLayout(context);
        contentContainer.addView(paletteStripContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 52));

        inlinePaletteView = new RecyclerListView(context, rp);
        inlinePaletteView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false));
        inlinePaletteView.setItemAnimator(null);
        inlinePaletteView.setClipToPadding(false);
        inlinePaletteView.setPadding(dp(12), dp(6), dp(52), dp(6));
        inlinePaletteView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        inlinePaletteAdapter = new PaletteAdapter();
        inlinePaletteView.setAdapter(inlinePaletteAdapter);
        paletteStripContainer.addView(inlinePaletteView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER_VERTICAL));

        paletteSheetBtn = new ImageView(context);
        paletteSheetBtn.setImageResource(R.drawable.msg_list);
        paletteSheetBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        paletteSheetBtn.setContentDescription("Question Palette & Legend");
        paletteSheetBtn.setOnClickListener(v -> showFullPaletteLegendSheet());
        paletteStripContainer.addView(paletteSheetBtn, LayoutHelper.createFrame(40, 40, Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        sectionStripScroll = new HorizontalScrollView(context);
        sectionStripScroll.setHorizontalScrollBarEnabled(false);
        sectionStripScroll.setVisibility(View.GONE);
        sectionStripLayout = new LinearLayout(context);
        sectionStripLayout.setOrientation(LinearLayout.HORIZONTAL);
        sectionStripLayout.setPadding(dp(14), dp(8), dp(14), dp(8));
        sectionStripScroll.addView(sectionStripLayout);
        contentContainer.addView(sectionStripScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        sectionDivider = new View(context);
        sectionDivider.setVisibility(View.GONE);
        contentContainer.addView(sectionDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        questionPager = new RecyclerListView(context, rp) {
            @Override
            protected boolean allowSelectChildAtPosition(float x, float y) {
                return false;
            }

            @Override
            protected boolean allowSelectChildAtPosition(View child) {
                return false;
            }
        };
        questionPager.setDisableHighlightState(true);
        questionPager.setItemAnimator(null);
        questionPager.setOverScrollMode(View.OVER_SCROLL_NEVER);
        questionPagerLayoutManager = new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false);
        questionPager.setLayoutManager(questionPagerLayoutManager);
        questionSnapHelper = new PagerSnapHelper();
        questionSnapHelper.attachToRecyclerView(questionPager);
        questionPagerAdapter = new QuestionPagerAdapter();
        questionPager.setAdapter(questionPagerAdapter);
        questionPager.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    onQuestionPagerSettled();
                }
            }
        });
        contentContainer.addView(questionPager, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        footerDivider = new View(context);
        contentContainer.addView(footerDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        footerBar = new LinearLayout(context);
        footerBar.setOrientation(LinearLayout.VERTICAL);
        footerBar.setPadding(dp(12), dp(10), dp(12), dp(10));
        contentContainer.addView(footerBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout row1 = new LinearLayout(context);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        footerBar.addView(row1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        reviewBtn = createActionButton(context, "Mark Review");
        reviewBtn.setOnClickListener(v -> toggleReviewForCurrent());
        row1.addView(reviewBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 6, 0));

        clearBtn = createActionButton(context, LocaleController.getString(R.string.EveClearResponse));
        clearBtn.setOnClickListener(v -> clearCurrentAnswer());
        row1.addView(clearBtn, LayoutHelper.createLinear(0, 44, 1f, 6, 0, 0, 0));

        LinearLayout row2 = new LinearLayout(context);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        footerBar.addView(row2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        prevBtn = createActionButton(context, LocaleController.getString(R.string.EvePrevious));
        prevBtn.setOnClickListener(v -> navigateRelative(-1));
        row2.addView(prevBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 6, 0));

        nextBtn = createActionButton(context, "Save & Next");
        nextBtn.setOnClickListener(v -> {
            if (isLastFilteredQuestion()) {
                saveDraftAnswers();
                promptSubmitConfirmation();
            } else {
                navigateRelative(1);
            }
        });
        row2.addView(nextBtn, LayoutHelper.createLinear(0, 44, 1f, 6, 0, 0, 0));

        setupActionBar(context, title, rp);

        mainColumn.setPadding(0, AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight(), 0, 0);
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame, (v, insets) -> {
            final Insets sys = AndroidUtilities.getDefaultWindowInsets(insets, false);
            navBarHeight = sys.bottom;
            mainColumn.setPadding(0, sys.top + ActionBar.getCurrentActionBarHeight(), 0, sys.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        applyThemeColors();
        updateOfflineBannerVisibility();
        fragmentView = rootFrame;
        startTestSession();
        return rootFrame;
    }

    private void setupActionBar(Context context, String title, Theme.ResourcesProvider rp) {
        if (actionBar == null) {
            actionBar = createActionBar(context);
        }
        actionBar.setAddToContainer(false);
        actionBar.setCastShadows(false);
        actionBar.setOccupyStatusBar(true);
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);

        CharSequence decodedTitle;
        try {
            decodedTitle = EveAnimatedEmojiHelper.decode(title, actionBar.getTitleFontMetricsInt());
        } catch (Throwable ignored) {
            decodedTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(title);
        }
        actionBar.setTitle(decodedTitle);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    onBackPressed(true);
                } else if (id == ID_TOGGLE_LANG) {
                    toggleQuestionLanguage();
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        menu.removeAllViews();

        timerContainer = new LinearLayout(context);
        timerContainer.setOrientation(LinearLayout.HORIZONTAL);
        timerContainer.setGravity(Gravity.CENTER_VERTICAL);
        timerContainer.setPadding(dp(8), dp(4), dp(10), dp(4));
        timerContainer.setVisibility(View.GONE);

        circularTimerView = new CircularTimerView(context, rp);
        circularTimerView.setShowCenterText(false);
        timerContainer.addView(circularTimerView, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        timerReadoutView = new TextView(context);
        timerReadoutView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        timerReadoutView.setTypeface(AndroidUtilities.bold());
        timerReadoutView.setSingleLine(true);
        timerReadoutView.setText("00:00");
        timerContainer.addView(timerReadoutView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        menu.addView(timerContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 32, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        langMenuItem = menu.addItem(ID_TOGGLE_LANG, preferHindi ? "HI" : "EN");
        if (langMenuItem.getTextView() != null) {
            langMenuItem.getTextView().setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            langMenuItem.getTextView().setPadding(dp(8), 0, dp(8), 0);
        }
        langMenuItem.setContentDescription("Switch Language");
        langMenuItem.setVisibility(View.GONE);

        AndroidUtilities.removeFromParent(actionBar);
        rootFrame.addView(actionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP));
    }

    private void applyThemeColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        int white = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);

        if (rootFrame != null) rootFrame.setBackgroundColor(white);
        if (mainColumn != null) mainColumn.setBackgroundColor(white);
        if (contentContainer != null) contentContainer.setBackgroundColor(white);
        if (actionBar != null) {
            actionBar.setBackgroundColor(white);
            actionBar.setTitleColor(black);
            actionBar.setSubtitleColor(grayText);
            actionBar.setItemsColor(black, false);
            actionBar.setItemsBackgroundColor(selector, false);
        }
        if (langMenuItem != null && langMenuItem.getTextView() != null) {
            langMenuItem.getTextView().setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
        }
        if (loadingBar != null) loadingBar.setProgressColor(accent);
        if (statusMessageView != null) statusMessageView.setTextColor(grayText);

        if (offlineBanner != null) {
            offlineBanner.setBackgroundColor(Theme.multAlpha(orange, 0.14f));
            offlineBanner.setTextColor(orange);
        }
        if (paletteStripContainer != null) paletteStripContainer.setBackgroundColor(white);
        if (paletteSheetBtn != null) {
            paletteSheetBtn.setColorFilter(accent);
            paletteSheetBtn.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.12f)));
        }
        if (sectionStripScroll != null) sectionStripScroll.setBackgroundColor(white);
        if (sectionDivider != null) sectionDivider.setBackgroundColor(divider);
        if (questionPager != null) questionPager.setBackgroundColor(white);
        if (footerDivider != null) footerDivider.setBackgroundColor(divider);
        if (footerBar != null) footerBar.setBackgroundColor(white);

        if (errorCard != null) {
            errorCard.setBackground(createRoundedBorderDrawable(dp(16), white, Theme.multAlpha(divider, 0.8f), Math.max(1, dp(0.8f))));
            if (errorTitleView != null) errorTitleView.setTextColor(black);
            if (errorBodyView != null) errorBodyView.setTextColor(grayText);
            if (errorRetryBtn != null) styleActionButton(errorRetryBtn, true, false);
            if (errorBackBtn != null) styleActionButton(errorBackBtn, false, false);
        }

        if (sections.size() > 1) {
            rebuildSectionPills();
        }
        if (inlinePaletteAdapter != null) {
            inlinePaletteAdapter.notifyDataSetChanged();
        }
        if (questionPagerAdapter != null && !filteredIndices.isEmpty()) {
            questionPagerAdapter.notifyItemRangeChanged(0, filteredIndices.size(), PAYLOAD_REFRESH);
        }
        updateFooterButtons();
        updateTimerPill(computeSecondsLeft());
    }

    private void updateOfflineBannerVisibility() {
        if (offlineBanner == null) return;
        if (pendingOfflineSubmit) {
            offlineBanner.setText("Answers Saved Offline \u2014 Tap to Retry Submit");
            offlineBanner.setVisibility(View.VISIBLE);
            return;
        }
        offlineBanner.setText("Offline mode \u2022 Answers saved locally");
        boolean online = true;
        try {
            online = ApplicationLoader.isNetworkOnline();
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: network state check failed", ignored);
        }
        offlineBanner.setVisibility(online ? View.GONE : View.VISIBLE);
    }

    private int computeSecondsLeft() {
        if (timeLimitSeconds <= 0 || timerAnchorElapsedMs <= 0L) {
            return remainingSeconds;
        }
        long elapsedSec = (SystemClock.elapsedRealtime() - timerAnchorElapsedMs) / 1000L;
        return Math.max(0, remainingSeconds - (int) elapsedSec);
    }

    private int getLiveSecondsForQuestion(@Nullable String questionId) {
        if (TextUtils.isEmpty(questionId)) {
            return 0;
        }
        Integer saved = perQuestionSeconds.get(questionId);
        int base = saved != null ? saved : 0;
        EveExamModels.TestQuestion active = currentQuestion();
        if (active != null && questionId.equals(active.id) && !finishedAttempt && !submitting && questionShownElapsedMs > 0L) {
            int liveDelta = (int) Math.max(0L, (SystemClock.elapsedRealtime() - questionShownElapsedMs) / 1000L);
            return base + liveDelta;
        }
        return base;
    }

    private TextView createActionButton(Context context, String label) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setPadding(dp(8), 0, dp(8), 0);
        styleActionButton(tv, false, false);
        return tv;
    }

    private static int resolveMarkedReviewColor(@Nullable Theme.ResourcesProvider rp) {
        int yellow = Theme.getColor(Theme.key_color_yellow, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        return ColorUtils.blendARGB(yellow, orange, 0.35f);
    }

    public static int resolveRestoredFurthestRevealedPos(int savedPos, int currentPos, int maxVisitedPos, int totalCount) {
        if (totalCount <= 0) {
            return 0;
        }
        int maxIdx = Math.max(savedPos, Math.max(currentPos, maxVisitedPos));
        return Math.max(0, Math.min(totalCount - 1, maxIdx));
    }

    private void styleActionButton(TextView tv, boolean primary, boolean activeWarning) {
        Theme.ResourcesProvider rp = getResourceProvider();
        int bgColor;
        int fgColor;
        int pressedColor;
        if (activeWarning) {
            bgColor = resolveMarkedReviewColor(rp);
            fgColor = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            pressedColor = Theme.multAlpha(fgColor, 0.18f);
        } else if (primary) {
            bgColor = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            fgColor = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            pressedColor = Theme.multAlpha(fgColor, 0.18f);
        } else {
            bgColor = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            fgColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            pressedColor = Theme.getColor(Theme.key_listSelector, rp);
        }
        tv.setTextColor(fgColor);
        tv.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(22), bgColor, pressedColor));
    }

    private static Drawable createRoundedBorderDrawable(int radiusPx, int fillColor, int strokeColor, int strokeWidthPx) {
        float[] outer = new float[] { radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx };
        ShapeDrawable fill = new ShapeDrawable(new RoundRectShape(outer, null, null));
        fill.getPaint().setColor(fillColor);
        if (strokeWidthPx <= 0 || Color.alpha(strokeColor) == 0) {
            return fill;
        }
        float innerR = Math.max(0f, radiusPx - strokeWidthPx);
        float[] inner = new float[] { innerR, innerR, innerR, innerR, innerR, innerR, innerR, innerR };
        RectF inset = new RectF(strokeWidthPx, strokeWidthPx, strokeWidthPx, strokeWidthPx);
        ShapeDrawable ring = new ShapeDrawable(new RoundRectShape(outer, inset, inner));
        ring.getPaint().setColor(strokeColor);
        return new LayerDrawable(new Drawable[] { fill, ring });
    }

    private static Drawable createRoundedBorderSelectorDrawable(
            int radiusPx, int fillColor, int strokeColor, int strokeWidthPx, int rippleColor) {
        Drawable content = createRoundedBorderDrawable(radiusPx, fillColor, strokeColor, strokeWidthPx);
        float[] radii = new float[] { radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx };
        ShapeDrawable mask = new ShapeDrawable(new RoundRectShape(radii, null, null));
        mask.getPaint().setColor(Color.WHITE);
        return new BaseCell.RippleDrawableSafe(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private void showErrorCard(String title, String message, boolean showRetry) {
        if (loadingBar != null) loadingBar.setVisibility(View.GONE);
        if (statusMessageView != null) statusMessageView.setVisibility(View.GONE);
        if (contentContainer != null) contentContainer.setVisibility(View.GONE);
        if (errorCard != null) {
            errorCard.setVisibility(View.VISIBLE);
            errorTitleView.setText(!TextUtils.isEmpty(title) ? title : "Unable to Load Test");
            errorBodyView.setText(!TextUtils.isEmpty(message) ? message : "Please try again or return to the test list.");
            errorRetryBtn.setVisibility(showRetry ? View.VISIBLE : View.GONE);
        }
    }

    private void startTestSession() {
        try {
            startTestSessionInternal();
        } catch (Throwable err) {
            FileLog.e("EveTestPlayerFragment startTestSession crash guarded", err);
            showErrorCard("Could Not Start Test", err.getMessage() != null ? err.getMessage() : "Unable to start test session.", true);
        }
    }

    private void startTestSessionInternal() {
        if (destroyed || getParentActivity() == null) {
            return;
        }
        if (mistakeDrillMode) {
            if (drillItems.isEmpty()) {
                showErrorCard("No Mistakes to Drill", "All caught up! No questions are queued for practice.", false);
                return;
            }
            List<EveExamModels.TestQuestion> qs = new ArrayList<>();
            for (EveExamModels.MistakeDrillItem it : drillItems) {
                qs.add(it.question);
            }
            allQuestions = qs;
            omrFifthOptionEnabled = false;
            timeLimitSeconds = 0;
            remainingSeconds = 0;
            timerAnchorElapsedMs = 0L;
            if (timerContainer != null) timerContainer.setVisibility(View.GONE);
            if (actionBar != null) {
                actionBar.setTitle("Mistake Drill \u2022 1/" + allQuestions.size());
                if (!TextUtils.isEmpty(drillTitle)) {
                    actionBar.setSubtitle(drillTitle);
                }
            }
            buildSections();
            applySectionFilter("");
            if (questionPagerAdapter != null) {
                questionPagerAdapter.notifyDataSetChanged();
            }
            boolean anyHindi = false;
            for (EveExamModels.TestQuestion q : allQuestions) {
                if (q.hasHindiVariant()) {
                    anyHindi = true;
                    break;
                }
            }
            if (langMenuItem != null) {
                langMenuItem.setVisibility(anyHindi ? View.VISIBLE : View.GONE);
                langMenuItem.setText(preferHindi ? "HI" : "EN");
            }
            loadingBar.setVisibility(View.GONE);
            statusMessageView.setVisibility(View.GONE);
            if (errorCard != null) errorCard.setVisibility(View.GONE);
            contentContainer.setVisibility(View.VISIBLE);
            EveExamModels.TestQuestion firstQ = currentQuestion();
            if (firstQ != null) visitedIds.add(firstQ.id);
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            syncPagerAndUiAfterJump(true);
            return;
        }
        if (TextUtils.isEmpty(attemptKey)) {
            showErrorCard("Test Unavailable", "Invalid mock test identifier. Please go back and try again.", false);
            return;
        }
        if (EveExamRepository.getInstance().hasPendingSubmit(attemptKey)) {
            pendingOfflineSubmit = true;
        }
        String draftAttemptId = loadSavedClientAttemptId();
        String sourceExamId = exam != null ? exam.id : (test != null ? test.examId : "");
        String testId = test != null ? test.id : "";
        if (errorCard != null) errorCard.setVisibility(View.GONE);
        if (contentContainer != null) contentContainer.setVisibility(View.GONE);
        loadingBar.setVisibility(View.VISIBLE);
        statusMessageView.setVisibility(View.VISIBLE);
        statusMessageView.setText("Preparing live test session...");

        boolean isOnlineNow = true;
        try {
            isOnlineNow = ApplicationLoader.isNetworkOnline();
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: startup network check failed", ignored);
        }
        if (!isOnlineNow && EveExamRepository.getInstance().hasOfflineTest(attemptKey)) {
            EveExamModels.StartAttemptResult offlineRes = EveExamRepository.getInstance().loadOfflineStartResult(attemptKey, sourceExamId, testId);
            if (offlineRes != null && !offlineRes.questions.isEmpty()) {
                offlineAttemptMode = true;
                tutorMode = false;
                applyOfflineOrOnlineStart(offlineRes, true);
                return;
            }
        }

        EveExamRepository.getInstance().startOrResumeAttempt(attemptKey, sourceExamId, testId, draftAttemptId, (res, err) -> {
            if (destroyed || getParentActivity() == null) {
                return;
            }
            try {
                updateOfflineBannerVisibility();
                String guard = validateStartupSession(attemptKey, res, err);
                if ("ALREADY_SUBMITTED".equals(guard)) {
                    clearSavedDraft();
                    openExistingSubmittedAttempt(res.completedAttemptId);
                    return;
                }
                if (!guard.isEmpty()) {
                    if (res == null && EveExamRepository.getInstance().hasOfflineTest(attemptKey)) {
                        EveExamModels.StartAttemptResult offlineRes = EveExamRepository.getInstance().loadOfflineStartResult(attemptKey, sourceExamId, testId);
                        if (offlineRes != null && !offlineRes.questions.isEmpty()) {
                            offlineAttemptMode = true;
                            tutorMode = false;
                            applyOfflineOrOnlineStart(offlineRes, true);
                            return;
                        }
                    }
                    boolean canRetry = res == null || !res.alreadySubmitted;
                    String title = (res != null && res.questions != null && res.questions.isEmpty())
                            ? "No Questions Available"
                            : "Could Not Start Test";
                    showErrorCard(title, guard, canRetry);
                    return;
                }

                List<EveExamModels.TestQuestion> cleanQuestions = new ArrayList<>();
                for (EveExamModels.TestQuestion q : res.questions) {
                    if (q != null) {
                        cleanQuestions.add(q);
                    }
                }
                if (cleanQuestions.isEmpty()) {
                    showErrorCard("No Questions Available", "No valid questions were found for this test.", false);
                    return;
                }

                clientAttemptId = res.clientAttemptId != null ? res.clientAttemptId : "";
                allQuestions = cleanQuestions;
                omrFifthOptionEnabled = res.omrFifthOptionEnabled || (exam != null && exam.omrFifthOptionEnabled);
                disqualifyBlankPct = res.disqualifyBlankPct > 0.0
                        ? res.disqualifyBlankPct
                        : (exam != null ? exam.disqualifyBlankPct : 10.0);
                blankPenaltyText = !TextUtils.isEmpty(res.blankPenaltyText) && !"0".equals(res.blankPenaltyText)
                        ? res.blankPenaltyText
                        : (exam != null ? exam.blankPenaltyText : "0");
                activePlayerInstance = this;
                timeLimitSeconds = Math.max(0, res.timeLimitSeconds);
                remainingSeconds = res.remainingSeconds > 0 ? res.remainingSeconds : timeLimitSeconds;
                timerAnchorElapsedMs = SystemClock.elapsedRealtime();

                restoreDraftAnswers();
                buildSections();
                applySectionFilter("");
                if (questionPagerAdapter != null) {
                    questionPagerAdapter.notifyDataSetChanged();
                }

                boolean anyHindi = false;
                for (EveExamModels.TestQuestion q : allQuestions) {
                    if (q.hasHindiVariant()) {
                        anyHindi = true;
                        break;
                    }
                }
                boolean showBilingualToggle = anyHindi || (exam != null && exam.isBilingual());
                if (anyHindi && exam == null) {
                    try {
                        if (EveExamRepository.getInstance().getAttemptLanguage(attemptKey) == null) {
                            preferHindi = true;
                        }
                    } catch (Throwable ignored) {
                        FileLog.e("EveTestPlayer: failed to read saved attempt language", ignored);
                    }
                }
                if (langMenuItem != null) {
                    langMenuItem.setVisibility(showBilingualToggle ? View.VISIBLE : View.GONE);
                    langMenuItem.setText(preferHindi ? "HI" : "EN");
                }

                loadingBar.setVisibility(View.GONE);
                statusMessageView.setVisibility(View.GONE);
                if (errorCard != null) errorCard.setVisibility(View.GONE);
                contentContainer.setVisibility(View.VISIBLE);

                EveExamModels.TestQuestion initialQ = currentQuestion();
                if (initialQ != null) {
                    visitedIds.add(initialQ.id);
                }
                questionShownElapsedMs = SystemClock.elapsedRealtime();
                syncPagerAndUiAfterJump(true);
                updateTimerPill(remainingSeconds);
                timerHandler.removeCallbacks(timerRunnable);
                timerHandler.postDelayed(timerRunnable, 1000L);
            } catch (Throwable callbackErr) {
                FileLog.e("EveTestPlayerFragment start callback crash guarded", callbackErr);
                showErrorCard("Could Not Start Test", "Malformed question data received. Please retry or go back.", true);
            }
        });
    }

    private void openExistingSubmittedAttempt(String attemptId) {
        if (destroyed || getParentActivity() == null) return;
        statusMessageView.setText("Loading submitted test result...");
        EveExamRepository.getInstance().loadAttemptById(attemptId, (attemptResult, err) -> {
            if (destroyed || getParentActivity() == null) return;
            if (attemptResult == null) {
                String msg = !TextUtils.isEmpty(err) ? err : "Attempt already submitted, unable to load saved result.";
                showErrorCard("Already Submitted", msg, true);
                return;
            }
            finishedAttempt = true;
            if (activePlayerInstance == this) {
                activePlayerInstance = null;
            }
            openResultSafely(attemptResult);
        });
    }

    private void applyOfflineOrOnlineStart(@NonNull EveExamModels.StartAttemptResult res, boolean fromOffline) {
        clientAttemptId = res.clientAttemptId != null ? res.clientAttemptId : "";
        allQuestions = new ArrayList<>(res.questions);
        omrFifthOptionEnabled = res.omrFifthOptionEnabled || (exam != null && exam.omrFifthOptionEnabled);
        disqualifyBlankPct = res.disqualifyBlankPct > 0.0
                ? res.disqualifyBlankPct
                : (exam != null ? exam.disqualifyBlankPct : 10.0);
        blankPenaltyText = !TextUtils.isEmpty(res.blankPenaltyText) && !"0".equals(res.blankPenaltyText)
                ? res.blankPenaltyText
                : (exam != null ? exam.blankPenaltyText : "0");
        activePlayerInstance = this;
        timeLimitSeconds = Math.max(0, res.timeLimitSeconds);
        remainingSeconds = res.remainingSeconds > 0 ? res.remainingSeconds : timeLimitSeconds;
        timerAnchorElapsedMs = SystemClock.elapsedRealtime();
        restoreDraftAnswers();
        buildSections();
        applySectionFilter("");
        if (questionPagerAdapter != null) {
            questionPagerAdapter.notifyDataSetChanged();
        }
        boolean anyHindi = false;
        for (EveExamModels.TestQuestion q : allQuestions) {
            if (q != null && q.hasHindiVariant()) {
                anyHindi = true;
                break;
            }
        }
        if (langMenuItem != null) {
            langMenuItem.setVisibility(anyHindi ? View.VISIBLE : View.GONE);
            langMenuItem.setText(preferHindi ? "HI" : "EN");
        }
        loadingBar.setVisibility(View.GONE);
        statusMessageView.setVisibility(View.GONE);
        if (errorCard != null) errorCard.setVisibility(View.GONE);
        contentContainer.setVisibility(View.VISIBLE);
        if (fromOffline && offlineBanner != null) {
            offlineBanner.setText("Offline Mode • Answers will auto-submit when online");
            offlineBanner.setVisibility(View.VISIBLE);
        }
        EveExamModels.TestQuestion firstQ = currentQuestion();
        if (firstQ != null) visitedIds.add(firstQ.id);
        questionShownElapsedMs = SystemClock.elapsedRealtime();
        syncPagerAndUiAfterJump(true);
        if (timeLimitSeconds > 0) {
            timerHandler.removeCallbacks(timerRunnable);
            timerHandler.postDelayed(timerRunnable, 1000L);
        }
        if (fromOffline && BulletinFactory.canShowBulletin(this)) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Started offline from saved download.").show();
        }
    }

    private void openResultSafely(EveExamModels.AttemptResult attemptResult) {
        if (destroyed || getParentActivity() == null || attemptResult == null) {
            return;
        }
        if (!firstSelectedAnswers.isEmpty()) {
            EveExamRepository.getInstance().saveFirstAnswerPicks(attemptResult.attemptId, firstSelectedAnswers);
            EveExamRepository.getInstance().saveFirstAnswerPicks(attemptKey, firstSelectedAnswers);
        }
        try {
            org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(
                    this, new EveTestResultFragment(exam, test, attemptKey, attemptResult), true);
        } catch (Throwable t) {
            FileLog.e("EveTestPlayerFragment openResultSafely error", t);
            showErrorCard("Unable to Open Result", "Please reopen the test to view your saved result.", true);
        }
    }

    private static File resolveCachedDiagramFile(@NonNull Context context, @NonNull String resolvedUrl) {
        File dir = new File(context.getCacheDir(), "eve_diagrams");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return new File(dir, "diag_" + Integer.toHexString(resolvedUrl.hashCode()) + ".img");
    }

    private static @Nullable File downloadDiagramToCache(@NonNull Context context, @NonNull String resolvedUrl) {
        File out = resolveCachedDiagramFile(context, resolvedUrl);
        if (out.exists() && out.length() > 0L) {
            return out;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(resolvedUrl).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) {
                return null;
            }
            File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) != -1) {
                    fos.write(buf, 0, r);
                }
            }
            if (tmp.renameTo(out)) {
                return out;
            }
            return tmp;
        } catch (Throwable t) {
            FileLog.e("EveTestPlayer: diagram fetch failed", t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void bindDiagramImage(@Nullable BaseFragment fragment, @NonNull ImageView imageView, @Nullable String rawUrl) {
        String resolved = EveBackendClient.resolveMediaUrl(rawUrl);
        if (resolved.isEmpty()) {
            imageView.setVisibility(View.GONE);
            imageView.setImageDrawable(null);
            imageView.setOnClickListener(null);
            imageView.setTag(null);
            return;
        }
        imageView.setVisibility(View.VISIBLE);
        imageView.setTag(resolved);
        imageView.setOnClickListener(v -> openDiagramInPhotoViewer(fragment, resolved));
        Context ctx = imageView.getContext();
        if (ctx == null) return;
        DIAGRAM_EXECUTOR.execute(() -> {
            File cached = downloadDiagramToCache(ctx, resolved);
            if (cached == null) return;
            Bitmap bmp = BitmapFactory.decodeFile(cached.getAbsolutePath());
            if (bmp == null) return;
            AndroidUtilities.runOnUIThread(() -> {
                if (resolved.equals(imageView.getTag())) {
                    imageView.setImageBitmap(bmp);
                }
            });
        });
    }

    public static void openDiagramInPhotoViewer(@Nullable BaseFragment fragment, @Nullable String rawUrl) {
        if (fragment == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null) return;
        String resolved = EveBackendClient.resolveMediaUrl(rawUrl);
        if (resolved.isEmpty()) return;
        DIAGRAM_EXECUTOR.execute(() -> {
            File cached = downloadDiagramToCache(act, resolved);
            AndroidUtilities.runOnUIThread(() -> {
                if (cached == null || fragment.getParentActivity() == null) {
                    if (BulletinFactory.canShowBulletin(fragment)) {
                        BulletinFactory.of(fragment).createErrorBulletin("Unable to open diagram.").show();
                    }
                    return;
                }
                try {
                    PhotoViewer.getInstance().setParentActivity(fragment);
                    PhotoViewer.getInstance().openPhoto(
                            null,
                            ImageLocation.getForPath(cached.getAbsolutePath()),
                            new PhotoViewer.EmptyPhotoViewerProvider() {
                                @Override
                                public boolean allowCaption() {
                                    return false;
                                }
                            }
                    );
                } catch (Throwable t) {
                    FileLog.e("EveTestPlayer: PhotoViewer openPhoto failed", t);
                }
            });
        });
    }

    private void buildSections() {
        Set<String> unique = new LinkedHashSet<>();
        for (EveExamModels.TestQuestion q : allQuestions) {
            if (!q.topic.isEmpty()) {
                unique.add(q.topic);
            }
        }
        sections = new ArrayList<>(unique);
        if (sections.size() > 1 && getParentActivity() != null) {
            sectionStripScroll.setVisibility(View.VISIBLE);
            if (sectionDivider != null) sectionDivider.setVisibility(View.VISIBLE);
            rebuildSectionPills();
        } else {
            sectionStripScroll.setVisibility(View.GONE);
            if (sectionDivider != null) sectionDivider.setVisibility(View.GONE);
        }
    }

    private void rebuildSectionPills() {
        Activity activity = getParentActivity();
        if (activity == null || sectionStripLayout == null) return;
        sectionStripLayout.removeAllViews();
        addSectionPill(activity, "", LocaleController.getString(R.string.EveAllSections));
        for (String sec : sections) {
            addSectionPill(activity, sec, sec);
        }
    }

    private void addSectionPill(Context context, String sectionKey, String label) {
        Theme.ResourcesProvider rp = getResourceProvider();
        TextView chip = EveAnimatedEmojiHelper.createEmojiTextView(context);
        EveAnimatedEmojiHelper.bindText(chip, label);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setPadding(dp(12), dp(6), dp(12), dp(6));
        boolean active = sectionKey.equals(selectedSection);
        int bgColor = active ? Theme.getColor(Theme.key_featuredStickers_addButton, rp) : Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int pressedColor = active
                ? Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_buttonText, rp), 0.18f)
                : Theme.getColor(Theme.key_listSelector, rp);
        chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(14), bgColor, pressedColor));
        chip.setTextColor(active ? Theme.getColor(Theme.key_featuredStickers_buttonText, rp) : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        chip.setOnClickListener(v -> {
            recordCurrentQuestionTime();
            applySectionFilter(sectionKey);
            EveExamModels.TestQuestion activeQ = currentQuestion();
            if (activeQ != null) {
                visitedIds.add(activeQ.id);
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            rebuildSectionPills();
            syncPagerAndUiAfterJump(true);
        });
        sectionStripLayout.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
    }

    private void applySectionFilter(String sectionKey) {
        selectedSection = sectionKey != null ? sectionKey : "";
        filteredIndices = new ArrayList<>();
        for (int i = 0; i < allQuestions.size(); i++) {
            EveExamModels.TestQuestion q = allQuestions.get(i);
            if (selectedSection.isEmpty() || selectedSection.equalsIgnoreCase(q.topic)) {
                filteredIndices.add(i);
            }
        }
        if (filteredIndices.isEmpty() && !allQuestions.isEmpty()) {
            for (int i = 0; i < allQuestions.size(); i++) {
                filteredIndices.add(i);
            }
        }
        if (!filteredIndices.contains(currentQuestionIdx) && !filteredIndices.isEmpty()) {
            currentQuestionIdx = filteredIndices.get(0);
        }
        recomputeFurthestRevealedPos();
    }

    private void recomputeFurthestRevealedPos() {
        int currentPos = Math.max(0, filteredPosOf(currentQuestionIdx));
        int savedPos = 0;
        int maxVisitedPos = 0;
        for (int i = 0; i < filteredIndices.size(); i++) {
            int gIdx = filteredIndices.get(i);
            if (selectedSection.isEmpty() && gIdx <= savedFurthestGlobalIdx) {
                savedPos = Math.max(savedPos, i);
            }
            if (gIdx >= 0 && gIdx < allQuestions.size()) {
                EveExamModels.TestQuestion q = allQuestions.get(gIdx);
                if (q != null && (visitedIds.contains(q.id)
                        || !TextUtils.isEmpty(selectedAnswers.get(q.id))
                        || markedForReview.contains(q.id))) {
                    maxVisitedPos = Math.max(maxVisitedPos, i);
                }
            }
        }
        furthestRevealedPos = resolveRestoredFurthestRevealedPos(savedPos, currentPos, maxVisitedPos, filteredIndices.size());
        pendingRevealAnimatePos = -1;
    }

    private EveExamModels.TestQuestion currentQuestion() {
        if (allQuestions == null || currentQuestionIdx < 0 || currentQuestionIdx >= allQuestions.size()) {
            return null;
        }
        return allQuestions.get(currentQuestionIdx);
    }

    private void recordCurrentQuestionTime() {
        if (questionShownElapsedMs <= 0L) return;
        EveExamModels.TestQuestion q = currentQuestion();
        if (q == null) return;
        int deltaSec = (int) Math.max(0L, (SystemClock.elapsedRealtime() - questionShownElapsedMs) / 1000L);
        if (deltaSec > 0) {
            Integer existingSec = perQuestionSeconds.get(q.id);
            int prev = existingSec != null ? existingSec : 0;
            perQuestionSeconds.put(q.id, prev + deltaSec);
        }
        questionShownElapsedMs = SystemClock.elapsedRealtime();
    }

    private void syncPagerAndUiAfterJump(boolean immediateJump) {
        syncPagerAndUiAfterJump(immediateJump, -1);
    }

    private void syncPagerAndUiAfterJump(boolean immediateJump, int prevPos) {
        int fPos = filteredPosOf(currentQuestionIdx);
        if (questionPagerAdapter != null) {
            if (immediateJump) {
                questionPagerAdapter.notifyDataSetChanged();
            }
            if (fPos >= 0 && fPos < filteredIndices.size() && questionPager != null) {
                if (immediateJump || Math.abs(findCurrentPagerPosition() - fPos) > 2) {
                    programmaticTargetFilteredPos = -1;
                    questionPager.scrollToPosition(fPos);
                } else {
                    programmaticTargetFilteredPos = fPos;
                    questionPager.smoothScrollToPosition(fPos);
                }
            }
        }
        syncChromeForCurrentQuestion(prevPos, fPos);
    }

    private int findCurrentPagerPosition() {
        if (questionSnapHelper != null && questionPagerLayoutManager != null) {
            View snapped = questionSnapHelper.findSnapView(questionPagerLayoutManager);
            if (snapped != null) {
                return questionPagerLayoutManager.getPosition(snapped);
            }
        }
        return questionPagerLayoutManager != null ? questionPagerLayoutManager.findFirstVisibleItemPosition() : 0;
    }

    private void onQuestionPagerSettled() {
        if (destroyed || filteredIndices.isEmpty() || questionPagerLayoutManager == null) {
            return;
        }
        View snapped = questionSnapHelper != null ? questionSnapHelper.findSnapView(questionPagerLayoutManager) : null;
        int pos = snapped != null ? questionPagerLayoutManager.getPosition(snapped) : questionPagerLayoutManager.findFirstCompletelyVisibleItemPosition();
        if (pos < 0 || pos >= filteredIndices.size()) {
            return;
        }
        if (programmaticTargetFilteredPos >= 0) {
            int expected = programmaticTargetFilteredPos;
            programmaticTargetFilteredPos = -1;
            if (pos == expected && filteredIndices.get(pos) == currentQuestionIdx) {
                updateVisiblePageTimer();
                return;
            }
        }
        int newGlobalIdx = filteredIndices.get(pos);
        if (newGlobalIdx != currentQuestionIdx) {
            recordCurrentQuestionTime();
            int prevPos = filteredPosOf(currentQuestionIdx);
            currentQuestionIdx = newGlobalIdx;
            EveExamModels.TestQuestion newQ = currentQuestion();
            if (newQ != null) {
                visitedIds.add(newQ.id);
            }
            if (newGlobalIdx > savedFurthestGlobalIdx) {
                savedFurthestGlobalIdx = newGlobalIdx;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            saveDraftAnswers();
            syncChromeForCurrentQuestion(prevPos, pos);
        }
        updateVisiblePageTimer();
    }

    private void syncChromeForCurrentQuestion() {
        int fPos = filteredPosOf(currentQuestionIdx);
        syncChromeForCurrentQuestion(-1, fPos);
    }

    private void syncChromeForCurrentQuestion(int prevPos, int targetPos) {
        updateFooterButtons();
        if (mistakeDrillMode && actionBar != null && !allQuestions.isEmpty()) {
            actionBar.setTitle("Mistake Drill \u2022 " + (currentQuestionIdx + 1) + "/" + allQuestions.size());
        }
        int fPos = targetPos >= 0 ? targetPos : filteredPosOf(currentQuestionIdx);
        if (inlinePaletteAdapter != null) {
            if (fPos > furthestRevealedPos && fPos < filteredIndices.size()) {
                int oldEnd = furthestRevealedPos;
                furthestRevealedPos = fPos;
                pendingRevealAnimatePos = fPos;
                if (prevPos >= 0 && prevPos <= oldEnd) {
                    inlinePaletteAdapter.notifyItemChanged(prevPos);
                }
                inlinePaletteAdapter.notifyItemRangeInserted(oldEnd + 1, furthestRevealedPos - oldEnd);
            } else if (prevPos >= 0 && fPos >= 0 && prevPos != fPos
                    && prevPos < inlinePaletteAdapter.getItemCount()
                    && fPos < inlinePaletteAdapter.getItemCount()) {
                inlinePaletteAdapter.notifyItemChanged(prevPos);
                inlinePaletteAdapter.notifyItemChanged(fPos);
            } else {
                inlinePaletteAdapter.notifyDataSetChanged();
            }
            if (fPos >= 0 && fPos < inlinePaletteAdapter.getItemCount() && inlinePaletteView != null) {
                try {
                    if (fPos > 0) {
                        inlinePaletteView.smoothScrollToPosition(fPos);
                    } else {
                        inlinePaletteView.scrollToPosition(fPos);
                    }
                } catch (Throwable ignored) {
                    FileLog.e("EveTestPlayer: palette scroll failed", ignored);
                }
            }
        }
        updateVisiblePageTimer();
    }

    private void updateVisiblePageTimer() {
        if (questionPager == null || allQuestions.isEmpty()) return;
        EveExamModels.TestQuestion active = currentQuestion();
        if (active == null) return;
        String formatted = formatPerQuestionTime(getLiveSecondsForQuestion(active.id));
        for (int i = 0; i < questionPager.getChildCount(); i++) {
            View child = questionPager.getChildAt(i);
            RecyclerView.ViewHolder vh = questionPager.getChildViewHolder(child);
            if (vh instanceof QuestionPagerAdapter.PageHolder) {
                QuestionPagerAdapter.PageHolder holder = (QuestionPagerAdapter.PageHolder) vh;
                if (active.id.equals(holder.boundQuestionId)) {
                    holder.perQuestionTimerView.setText(formatted);
                }
            }
        }
    }

    private void refreshVisiblePageInPlace(String questionId, boolean animateRadio) {
        if (questionPager == null || TextUtils.isEmpty(questionId)) return;
        for (int i = 0; i < questionPager.getChildCount(); i++) {
            View child = questionPager.getChildAt(i);
            RecyclerView.ViewHolder vh = questionPager.getChildViewHolder(child);
            if (vh instanceof QuestionPagerAdapter.PageHolder) {
                QuestionPagerAdapter.PageHolder holder = (QuestionPagerAdapter.PageHolder) vh;
                if (questionId.equals(holder.boundQuestionId)) {
                    holder.updateSelectionAndActions(animateRadio);
                }
            }
        }
    }

    public static String resolvePrimaryFooterLabel(boolean isLastQuestion) {
        if (!isLastQuestion) {
            return "Save & Next";
        }
        if (ApplicationLoader.applicationContext != null) {
            try {
                String label = LocaleController.getString(R.string.EveSubmitTest);
                if (!TextUtils.isEmpty(label) && !label.startsWith("LOC_ERR")) {
                    return label;
                }
            } catch (Throwable ignored) {
                FileLog.e("EveTestPlayer: label lookup failed", ignored);
            }
        }
        return "Submit";
    }

    private void updateFooterButtons() {
        EveExamModels.TestQuestion q = currentQuestion();
        int fPos = filteredPosOf(currentQuestionIdx);
        boolean marked = q != null && markedForReview.contains(q.id);
        boolean hasAnswer = q != null && !TextUtils.isEmpty(selectedAnswers.get(q.id));

        if (reviewBtn != null) {
            reviewBtn.setText(marked ? "Marked" : "Mark Review");
            styleActionButton(reviewBtn, false, marked);
        }
        if (clearBtn != null) {
            styleActionButton(clearBtn, false, false);
            clearBtn.setEnabled(hasAnswer);
            clearBtn.setAlpha(hasAnswer ? 1f : 0.45f);
        }
        if (prevBtn != null) {
            styleActionButton(prevBtn, false, false);
            boolean canPrev = fPos > 0;
            prevBtn.setEnabled(canPrev);
            prevBtn.setAlpha(canPrev ? 1f : 0.45f);
        }
        if (nextBtn != null) {
            nextBtn.setText(resolvePrimaryFooterLabel(isLastFilteredQuestion()));
            styleActionButton(nextBtn, true, false);
        }
    }

    private void toggleQuestionLanguage() {
        preferHindi = !preferHindi;
        try {
            String nextLang = preferHindi ? "hindi" : "english";
            EveExamRepository.getInstance().setAttemptLanguage(attemptKey, nextLang);
            EveExamRepository.getInstance().setPreferredTestLanguage(nextLang);
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to persist test language", ignored);
        }
        if (langMenuItem != null) {
            langMenuItem.setText(preferHindi ? "HI" : "EN");
        }
        if (questionPagerAdapter != null && !filteredIndices.isEmpty()) {
            questionPagerAdapter.notifyItemRangeChanged(0, filteredIndices.size(), PAYLOAD_REFRESH);
        }
        BulletinFactory.of(EveTestPlayerFragment.this)
                .createSimpleBulletin(R.raw.info, preferHindi ? "Switched to Hindi" : "Switched to English")
                .show();
    }

    private void selectOptionForQuestion(String questionId, String letter) {
        if (TextUtils.isEmpty(questionId) || TextUtils.isEmpty(letter)) return;
        String upper = letter.trim().toUpperCase(Locale.US);
        if (!firstSelectedAnswers.containsKey(questionId) && !"E".equals(upper)) {
            firstSelectedAnswers.put(questionId, upper);
        }
        Set<String> elim = eliminatedOptions.get(questionId);
        if (elim != null) {
            elim.remove(upper);
        }
        selectedAnswers.put(questionId, upper);
        visitedIds.add(questionId);
        saveDraftAnswers();
        refreshVisiblePageInPlace(questionId, true);
        syncChromeForCurrentQuestion();
        if (tutorMode && !mistakeDrillMode && !offlineAttemptMode && test != null && (test.isTopicWise() || test.isPyq()) && !"E".equals(upper)) {
            triggerTutorCheck(questionId, upper);
        }
    }

    private void toggleEliminateOption(String questionId, String letter, @Nullable View view) {
        if (TextUtils.isEmpty(questionId) || TextUtils.isEmpty(letter)) return;
        String upper = letter.trim().toUpperCase(Locale.US);
        if ("E".equals(upper)) return;
        Set<String> elim = eliminatedOptions.get(questionId);
        if (elim == null) {
            elim = new HashSet<>();
            eliminatedOptions.put(questionId, elim);
        }
        if (elim.contains(upper)) {
            elim.remove(upper);
        } else {
            elim.add(upper);
        }
        if (view != null) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
        saveDraftAnswers();
        refreshVisiblePageInPlace(questionId, false);
    }

    private void triggerTutorCheck(@NonNull String questionId, @NonNull String selectedLetter) {
        if (test == null || tutorInFlight.contains(questionId)) return;
        tutorInFlight.add(questionId);
        refreshVisiblePageInPlace(questionId, false);
        EveExamRepository.getInstance().checkTutorAnswer(
                attemptKey, test.id, questionId, selectedLetter, (res, err) -> {
                    tutorInFlight.remove(questionId);
                    if (destroyed) return;
                    if (res != null) {
                        tutorResults.put(questionId, res);
                    } else if (!TextUtils.isEmpty(err) && BulletinFactory.canShowBulletin(EveTestPlayerFragment.this)) {
                        BulletinFactory.of(EveTestPlayerFragment.this).createErrorBulletin(err).show();
                    }
                    refreshVisiblePageInPlace(questionId, false);
                });
    }

    private void toggleReviewForCurrent() {
        EveExamModels.TestQuestion q = currentQuestion();
        if (q == null) return;
        if (markedForReview.contains(q.id)) {
            markedForReview.remove(q.id);
        } else {
            markedForReview.add(q.id);
        }
        saveDraftAnswers();
        syncChromeForCurrentQuestion();
    }

    private void toggleBookmarkForQuestion(String questionId) {
        if (TextUtils.isEmpty(questionId)) return;
        boolean next;
        if (bookmarkedIds.contains(questionId)) {
            bookmarkedIds.remove(questionId);
            next = false;
        } else {
            bookmarkedIds.add(questionId);
            next = true;
        }
        saveDraftAnswers();
        refreshVisiblePageInPlace(questionId, false);
        if (getParentActivity() != null) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.info, next ? "Question bookmarked" : "Bookmark removed").show();
        }
    }

    private void clearCurrentAnswer() {
        EveExamModels.TestQuestion q = currentQuestion();
        if (q == null) return;
        selectedAnswers.remove(q.id);
        saveDraftAnswers();
        refreshVisiblePageInPlace(q.id, true);
        syncChromeForCurrentQuestion();
    }

    private int filteredPosOf(int globalIdx) {
        return filteredIndices.indexOf(globalIdx);
    }

    private boolean isLastFilteredQuestion() {
        int pos = filteredPosOf(currentQuestionIdx);
        return pos >= 0 && pos == filteredIndices.size() - 1;
    }

    private void navigateRelative(int delta) {
        int pos = filteredPosOf(currentQuestionIdx);
        if (pos < 0) return;
        int nextPos = pos + delta;
        if (nextPos >= 0 && nextPos < filteredIndices.size()) {
            recordCurrentQuestionTime();
            int nextGlobalIdx = filteredIndices.get(nextPos);
            currentQuestionIdx = nextGlobalIdx;
            EveExamModels.TestQuestion q = currentQuestion();
            if (q != null) {
                visitedIds.add(q.id);
            }
            if (nextGlobalIdx > savedFurthestGlobalIdx) {
                savedFurthestGlobalIdx = nextGlobalIdx;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            saveDraftAnswers();
            syncPagerAndUiAfterJump(false, pos);
        }
    }

    private void jumpToFilteredQuestion(int globalIdx, boolean immediate) {
        if (globalIdx < 0 || globalIdx >= allQuestions.size()) return;
        int prevPos = filteredPosOf(currentQuestionIdx);
        if (globalIdx != currentQuestionIdx) {
            recordCurrentQuestionTime();
            currentQuestionIdx = globalIdx;
            EveExamModels.TestQuestion q = currentQuestion();
            if (q != null) {
                visitedIds.add(q.id);
            }
            if (globalIdx > savedFurthestGlobalIdx) {
                savedFurthestGlobalIdx = globalIdx;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            saveDraftAnswers();
        }
        syncPagerAndUiAfterJump(immediate, prevPos);
    }

    private void updateTimerPill(int secondsLeft) {
        if (timerContainer == null || circularTimerView == null || timerReadoutView == null) return;
        if (timeLimitSeconds <= 0) {
            timerContainer.setVisibility(View.GONE);
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        timerContainer.setVisibility(View.VISIBLE);
        circularTimerView.setTime(secondsLeft, timeLimitSeconds);
        timerReadoutView.setText(formatCountdownTime(secondsLeft));
        boolean low = isLowTimeWarning(secondsLeft, timeLimitSeconds);
        int color = low
                ? Theme.getColor(Theme.key_text_RedRegular, rp)
                : Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        timerReadoutView.setTextColor(low ? color : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        timerContainer.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(color, 0.12f)));
    }

    private void showReportQuestionDialog(@Nullable EveExamModels.TestQuestion q) {
        Activity activity = getParentActivity();
        if (activity == null || q == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        final int[] pickedIdx = { 0 };
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(4), 0, 0);

        LinearLayout reasonGroup = EveTestResultFragment.buildReportReasonGroup(
                activity,
                EveTestResultFragment.REPORT_REASONS,
                pickedIdx,
                rp
        );
        box.addView(reasonGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        org.telegram.ui.Components.EditTextBoldCursor commentInput = new org.telegram.ui.Components.EditTextBoldCursor(activity);
        commentInput.setHint("Optional details (up to 500 chars)");
        commentInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        commentInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        commentInput.setCursorColor(Theme.getColor(Theme.key_radioBackgroundChecked, rp));
        box.addView(commentInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 8, 20, 4));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(box);

        String examName = exam != null && !exam.examName.isEmpty() ? exam.examName : (test != null ? test.getDisplayTitle() : "Test");
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle(LocaleController.getString(R.string.EveReportQuestion));
        builder.setView(scroll);
        builder.setPositiveButton("Submit Report", (d, w) -> {
            String reason = EveTestResultFragment.REPORT_REASONS[pickedIdx[0]];
            String comment = commentInput.getText() != null ? commentInput.getText().toString().trim() : "";
            EveExamRepository.getInstance().submitQuestionReport(
                    q.id,
                    attemptKey,
                    examName,
                    q.getQuestionText(preferHindi),
                    reason,
                    comment,
                    (msg, err) -> {
                        if (destroyed || getParentActivity() == null) return;
                        if (!TextUtils.isEmpty(err)) {
                            BulletinFactory.of(this).createErrorBulletin(err).show();
                        } else {
                            BulletinFactory.of(this).createSuccessBulletin(msg).show();
                        }
                    }
            );
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(commentInput));
        showDialog(dialog);
    }

    private void promptSubmitConfirmation() {
        Activity activity = getParentActivity();
        if (activity == null || submitting || allQuestions.isEmpty()) return;
        if (mistakeDrillMode) {
            finishMistakeDrill();
            return;
        }
        recordCurrentQuestionTime();
        int answered = selectedAnswers.size();
        int marked = markedForReview.size();
        int unanswered = Math.max(0, allQuestions.size() - answered);
        String body = LocaleController.formatString(R.string.EveSubmitConfirmBody, answered, marked, unanswered);
        if (omrFifthOptionEnabled && !allQuestions.isEmpty()) {
            double unmarkedPct = (unanswered * 100.0) / allQuestions.size();
            if (unmarkedPct > disqualifyBlankPct) {
                body += String.format(Locale.US,
                        "\n\n\u26A0 OMR Disqualification Warning: %d question(s) (%.1f%%) are completely blank (>%.0f%% limit). "
                                + "Blank penalty (%s) + disqualification may apply \u2014 mark Option E for unattempted questions!",
                        unanswered, unmarkedPct, disqualifyBlankPct, blankPenaltyText);
            } else if (unanswered > 0 && !"0".equals(blankPenaltyText)) {
                body += String.format(Locale.US,
                        "\n\nNote: %d completely blank question(s) will incur blank penalty (%s). Mark Option E to skip safely.",
                        unanswered, blankPenaltyText);
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.EveSubmitConfirmTitle));
        builder.setMessage(body);
        builder.setPositiveButton(LocaleController.getString(R.string.EveSubmitTest), (d, w) -> performSubmit(false));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void finishMistakeDrill() {
        if (finishedAttempt) return;
        finishedAttempt = true;
        timerHandler.removeCallbacks(timerRunnable);
        List<String> newlyMasteredIds = new ArrayList<>();
        int answeredCount = 0;
        for (EveExamModels.MistakeDrillItem it : drillItems) {
            String picked = selectedAnswers.get(it.question.id);
            if (!TextUtils.isEmpty(picked)) {
                answeredCount++;
                if (picked.equalsIgnoreCase(it.correctAnswer)) {
                    newlyMasteredIds.add(it.question.id);
                }
            }
        }
        final int masteredCount = newlyMasteredIds.size();
        final int totalDrill = drillItems.size();
        if (!newlyMasteredIds.isEmpty()) {
            EveExamRepository.getInstance().setMistakesMastered(newlyMasteredIds, true, "drill", null);
        }
        Activity activity = getParentActivity();
        if (activity == null) {
            finishFragment();
            return;
        }
        String summary = String.format(Locale.US,
                "Mastered %d of %d mistakes!\n\nAttempted: %d/%d\nNewly mastered questions are automatically cleared from your Mistake Notebook.",
                masteredCount, totalDrill, answeredCount, totalDrill);
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Mistake Drill Complete");
        b.setMessage(summary);
        b.setPositiveButton("Review Solutions", (d, w) -> showDrillSolutionsDialog());
        b.setNegativeButton("Done", (d, w) -> finishFragment());
        AlertDialog summaryDialog = b.create();
        summaryDialog.setCancelable(false);
        showDialog(summaryDialog);
    }

    private void showDrillSolutionsDialog() {
        Activity activity = getParentActivity();
        if (activity == null) {
            finishFragment();
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(12));
        scroll.addView(box);

        for (int i = 0; i < drillItems.size(); i++) {
            EveExamModels.MistakeDrillItem it = drillItems.get(i);
            String picked = selectedAnswers.get(it.question.id);
            boolean skipped = TextUtils.isEmpty(picked);
            boolean right = !skipped && picked.equalsIgnoreCase(it.correctAnswer);

            TextView qTv = new TextView(activity);
            qTv.setText((i + 1) + ". " + it.question.getQuestionText(preferHindi));
            qTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            qTv.setTypeface(AndroidUtilities.bold());
            qTv.setTextColor(black);
            box.addView(qTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, i == 0 ? 0 : 12, 0, 4));

            TextView statusTv = new TextView(activity);
            String statusText = right
                    ? ("\u2713 Correct (" + it.correctAnswer + ") \u2022 Mastered")
                    : skipped
                    ? ("Skipped \u2022 Answer: " + it.correctAnswer)
                    : ("\u2717 Your pick: " + picked + " \u2022 Answer: " + it.correctAnswer);
            statusTv.setText(statusText);
            statusTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            statusTv.setTypeface(AndroidUtilities.bold());
            statusTv.setTextColor(right ? green : (skipped ? gray : red));
            box.addView(statusTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 3));

            String exp = (preferHindi && !it.explanationHi.trim().isEmpty()) ? it.explanationHi : it.explanation;
            if (it.explanationsLocked) {
                TextView lockTv = new TextView(activity);
                lockTv.setText("Explanation locked (EVE Premium)");
                lockTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                lockTv.setTextColor(gray);
                box.addView(lockTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
            } else if (!TextUtils.isEmpty(exp)) {
                TextView expTv = new TextView(activity);
                expTv.setText(exp);
                expTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                expTv.setTextColor(gray);
                expTv.setLineSpacing(dp(2), 1f);
                box.addView(expTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
            }

            if (i < drillItems.size() - 1) {
                View line = new View(activity);
                line.setBackgroundColor(divider);
                box.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 8, 0, 0));
            }
        }

        AlertDialog.Builder b = new AlertDialog.Builder(activity, rp);
        b.setTitle("Drill Solutions");
        b.setView(scroll);
        b.setPositiveButton("Done", (d, w) -> finishFragment());
        b.setOnDismissListener(d -> {
            if (!isFragmentFinishing() && !destroyed) {
                finishFragment();
            }
        });
        showDialog(b.create());
    }

    private void showFullPaletteLegendSheet() {
        Activity activity = getParentActivity();
        if (activity == null || allQuestions.isEmpty()) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int markedColor = resolveMarkedReviewColor(rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        int cAnswered = 0;
        int cMarked = 0;
        int cAnsweredMarked = 0;
        int cNotAnswered = 0;
        int cNotVisited = 0;
        for (EveExamModels.TestQuestion q : allQuestions) {
            boolean ans = !TextUtils.isEmpty(selectedAnswers.get(q.id));
            boolean mrk = markedForReview.contains(q.id);
            boolean vis = visitedIds.contains(q.id);
            DetailedPaletteState st = resolveDetailedPaletteState(ans, mrk, vis);
            if (st == DetailedPaletteState.ANSWERED_AND_MARKED) cAnsweredMarked++;
            else if (st == DetailedPaletteState.MARKED) cMarked++;
            else if (st == DetailedPaletteState.ANSWERED) cAnswered++;
            else if (st == DetailedPaletteState.VISITED) cNotAnswered++;
            else cNotVisited++;
        }

        BottomSheet.Builder builder = new BottomSheet.Builder(activity, false, rp);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(16));

        TextView title = new TextView(activity);
        title.setText("Question Palette (" + allQuestions.size() + ")");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(black);
        root.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout legendRow1 = new LinearLayout(activity);
        legendRow1.setOrientation(LinearLayout.HORIZONTAL);
        addLegendBadge(legendRow1, rp, green, 0, "Answered (" + cAnswered + ")", black);
        addLegendBadge(legendRow1, rp, markedColor, 0, "Marked (" + cMarked + ")", black);
        root.addView(legendRow1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        LinearLayout legendRow2 = new LinearLayout(activity);
        legendRow2.setOrientation(LinearLayout.HORIZONTAL);
        addLegendBadge(legendRow2, rp, markedColor, green, "Ans & Marked (" + cAnsweredMarked + ")", black);
        addLegendBadge(legendRow2, rp, Theme.multAlpha(accent, 0.16f), accent, "Not Answered (" + cNotAnswered + ")", black);
        root.addView(legendRow2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        LinearLayout legendRow3 = new LinearLayout(activity);
        legendRow3.setOrientation(LinearLayout.HORIZONTAL);
        addLegendBadge(legendRow3, rp, grayBg, divider, "Not Visited (" + cNotVisited + ")", gray);
        root.addView(legendRow3, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        ScrollView scroll = new ScrollView(activity);
        LinearLayout gridWrap = new LinearLayout(activity);
        gridWrap.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(gridWrap);

        final BottomSheet sheet = builder.setCustomView(root).create();
        int cols = 5;
        LinearLayout currentRow = null;
        for (int i = 0; i < allQuestions.size(); i++) {
            if (i % cols == 0) {
                currentRow = new LinearLayout(activity);
                currentRow.setOrientation(LinearLayout.HORIZONTAL);
                gridWrap.addView(currentRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
            }
            final int targetIdx = i;
            EveExamModels.TestQuestion q = allQuestions.get(i);
            boolean ans = !TextUtils.isEmpty(selectedAnswers.get(q.id));
            boolean mrk = markedForReview.contains(q.id);
            boolean vis = visitedIds.contains(q.id);
            DetailedPaletteState st = resolveDetailedPaletteState(ans, mrk, vis);

            int fill;
            int txtColor;
            int stroke = 0;
            if (st == DetailedPaletteState.ANSWERED_AND_MARKED) {
                fill = markedColor;
                txtColor = btnText;
                stroke = green;
            } else if (st == DetailedPaletteState.MARKED) {
                fill = markedColor;
                txtColor = btnText;
            } else if (st == DetailedPaletteState.ANSWERED) {
                fill = green;
                txtColor = btnText;
            } else if (st == DetailedPaletteState.VISITED) {
                fill = Theme.multAlpha(accent, 0.14f);
                txtColor = accent;
                stroke = Theme.multAlpha(accent, 0.55f);
            } else {
                fill = grayBg;
                txtColor = gray;
                stroke = Theme.multAlpha(divider, 0.7f);
            }

            TextView cell = new TextView(activity);
            cell.setText(String.valueOf(q.number));
            cell.setGravity(Gravity.CENTER);
            cell.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            cell.setTypeface(targetIdx == currentQuestionIdx ? AndroidUtilities.bold() : Typeface.DEFAULT);
            cell.setTextColor(txtColor);
            cell.setBackground(createRoundedBorderSelectorDrawable(
                    dp(10), fill, stroke, stroke != 0 ? Math.max(1, dp(st == DetailedPaletteState.ANSWERED_AND_MARKED ? 2f : 1f)) : 0,
                    Theme.getColor(Theme.key_listSelector, rp)));
            cell.setOnClickListener(v -> {
                sheet.dismiss();
                jumpToFilteredQuestion(targetIdx, false);
            });
            currentRow.addView(cell, LayoutHelper.createLinear(0, 44, 1f, 3, 0, 3, 0));
        }
        int rem = allQuestions.size() % cols;
        if (rem != 0 && currentRow != null) {
            for (int k = rem; k < cols; k++) {
                View spacer = new View(activity);
                currentRow.addView(spacer, LayoutHelper.createLinear(0, 44, 1f, 3, 0, 3, 0));
            }
        }
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, Math.min(dp(340), dp(52) * ((allQuestions.size() + cols - 1) / cols))));
        showDialog(sheet);
    }

    private static void addLegendBadge(
            LinearLayout row,
            Theme.ResourcesProvider rp,
            int fillColor,
            int strokeColor,
            String label,
            int textColor) {
        Context ctx = row.getContext();
        LinearLayout item = new LinearLayout(ctx);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(ctx);
        dot.setBackground(createRoundedBorderSelectorDrawable(
                dp(6), fillColor, strokeColor, strokeColor != 0 ? Math.max(1, dp(1.5f)) : 0, 0));
        item.addView(dot, LayoutHelper.createLinear(12, 12, 0, 0, 6, 0));
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        tv.setTextColor(textColor);
        item.addView(tv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        row.addView(item, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
    }

    private void performSubmit(boolean autoSubmitted) {
        if (mistakeDrillMode) {
            finishMistakeDrill();
            return;
        }
        if (submitting || finishedAttempt) return;
        submitting = true;
        recordCurrentQuestionTime();
        timerHandler.removeCallbacks(timerRunnable);

        if (actionBar != null) {
            actionBar.setSubtitle(autoSubmitted ? "Time up \u2014 submitting..." : "Submitting answers...");
        }

        JSONArray answersArr = new JSONArray();
        for (int i = 0; i < allQuestions.size(); i++) {
            EveExamModels.TestQuestion q = allQuestions.get(i);
            try {
                JSONObject obj = new JSONObject();
                obj.put("questionId", q.id);
                obj.put("number", q.number);
                obj.put("selected", selectedAnswers.containsKey(q.id) ? selectedAnswers.get(q.id) : "");
                obj.put("isBookmarked", bookmarkedIds.contains(q.id));
                obj.put("markedForReview", markedForReview.contains(q.id));
                Integer recorded = perQuestionSeconds.get(q.id);
                obj.put("timeTakenSeconds", recorded != null ? recorded : 0);
                answersArr.put(obj);
            } catch (Exception ignored) {
                FileLog.e("EveTestPlayer: failed to serialize answer for submit", ignored);
            }
        }

        String examName = exam != null && !exam.examName.isEmpty() ? exam.examName : (test != null ? test.getDisplayTitle() : "Test");
        String category = exam != null ? exam.category : "General";

        if (!firstSelectedAnswers.isEmpty()) {
            EveExamRepository.getInstance().saveFirstAnswerPicks(attemptKey, firstSelectedAnswers);
        }
        EveExamRepository.getInstance().submitAttempt(attemptKey, examName, category, clientAttemptId, answersArr, (result, err) -> {
            submitting = false;
            if (destroyed || getParentActivity() == null) return;
            if (result == null || !TextUtils.isEmpty(err)) {
                pendingOfflineSubmit = true;
                updateOfflineBannerVisibility();
                String msg = !TextUtils.isEmpty(err)
                        ? err
                        : "Network issue while submitting. Your answers are safely saved offline.";
                if (actionBar != null) {
                    actionBar.setSubtitle("Saved offline \u2014 retry submit");
                }
                Activity act = getParentActivity();
                if (act != null) {
                    AlertDialog.Builder retryDlg = new AlertDialog.Builder(act, getResourceProvider());
                    retryDlg.setTitle("Answers Saved Offline");
                    retryDlg.setMessage(msg + "\n\nYour complete test answers are saved locally and will auto-retry when back online.");
                    retryDlg.setPositiveButton("Retry Submit", (d, w) -> performSubmit(false));
                    retryDlg.setNegativeButton("Stay on Test", null);
                    showDialog(retryDlg.create());
                } else {
                    BulletinFactory.of(this).createErrorBulletin("Answers Saved Offline \u2014 Tap to Retry Submit").show();
                }
                questionShownElapsedMs = SystemClock.elapsedRealtime();
                timerHandler.postDelayed(timerRunnable, 1000L);
                return;
            }
            pendingOfflineSubmit = false;
            updateOfflineBannerVisibility();
            finishedAttempt = true;
            if (activePlayerInstance == this) {
                activePlayerInstance = null;
            }
            clearSavedDraft();
            openResultSafely(result);
            org.telegram.ui.eve.auth.EveMaintenanceFragment.applyPendingMaintenanceIfNeeded(getParentLayout());
        });
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (!invoked) {
            return super.onBackPressed(false);
        }
        if (finishedAttempt || allQuestions.isEmpty() || mistakeDrillMode) {
            return super.onBackPressed(true);
        }
        Activity activity = getParentActivity();
        if (activity == null) {
            return super.onBackPressed(true);
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        BottomSheet.Builder builder = new BottomSheet.Builder(activity, false, rp);
        builder.setTitle("Pause or Submit Test? Answers are saved locally.", true);
        CharSequence[] items = new CharSequence[] {
                "Pause & Exit",
                LocaleController.getString(R.string.EveSubmitTest),
                LocaleController.getString(R.string.Cancel)
        };
        int[] icons = new int[] {
                R.drawable.msg_archive,
                R.drawable.ic_ab_done,
                R.drawable.msg_close
        };
        builder.setItems(items, icons, (d, which) -> {
            if (which == 0) {
                recordCurrentQuestionTime();
                saveDraftAnswers();
                EveExamRepository.getInstance().pauseAttempt(attemptKey);
                finishedAttempt = true;
                if (activePlayerInstance == this) {
                    activePlayerInstance = null;
                }
                finishFragment();
            } else if (which == 1) {
                performSubmit(false);
            }
        });
        showDialog(builder.create());
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        updateOfflineBannerVisibility();
        if (!destroyed && !finishedAttempt && !submitting && !allQuestions.isEmpty()) {
            if (timerAnchorElapsedMs <= 0L) {
                timerAnchorElapsedMs = SystemClock.elapsedRealtime();
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            timerHandler.removeCallbacks(timerRunnable);
            timerHandler.post(timerRunnable);
        }
    }

    @Override
    public void onPause() {
        timerHandler.removeCallbacks(timerRunnable);
        if (!finishedAttempt && !allQuestions.isEmpty()) {
            remainingSeconds = computeSecondsLeft();
            timerAnchorElapsedMs = SystemClock.elapsedRealtime();
            recordCurrentQuestionTime();
            questionShownElapsedMs = 0L;
            saveDraftAnswers();
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        org.telegram.ui.ActionBar.INavigationLayout layout = getParentLayout();
        destroyed = true;
        if (activePlayerInstance == this) {
            activePlayerInstance = null;
        }
        timerHandler.removeCallbacks(timerRunnable);
        if (!finishedAttempt && !allQuestions.isEmpty()) {
            recordCurrentQuestionTime();
            questionShownElapsedMs = 0L;
            saveDraftAnswers();
            EveExamRepository.getInstance().pauseAttempt(attemptKey);
        }
        super.onFragmentDestroy();
        if (layout != null && !hasActiveAttemptInProgress()) {
            org.telegram.ui.eve.auth.EveMaintenanceFragment.applyPendingMaintenanceIfNeeded(layout);
        }
    }

    private String draftKey() {
        return "draft_" + attemptKey;
    }

    private String loadSavedClientAttemptId() {
        try {
            if (ApplicationLoader.applicationContext == null) return "";
            SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE);
            String raw = prefs.getString(draftKey(), "");
            if (raw.isEmpty()) return "";
            JSONObject obj = new JSONObject(raw);
            return obj.optString("clientAttemptId", "");
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void saveDraftAnswers() {
        if (mistakeDrillMode) return;
        try {
            if (ApplicationLoader.applicationContext == null) return;
            JSONObject root = new JSONObject();
            root.put("clientAttemptId", clientAttemptId);
            root.put("currentQuestionIdx", currentQuestionIdx);
            root.put("furthestRevealedGlobalIdx", Math.max(savedFurthestGlobalIdx, currentQuestionIdx));
            JSONObject picks = new JSONObject();
            for (Map.Entry<String, String> entry : selectedAnswers.entrySet()) {
                picks.put(entry.getKey(), entry.getValue());
            }
            root.put("picks", picks);
            JSONArray reviewArr = new JSONArray();
            for (String qId : markedForReview) {
                reviewArr.put(qId);
            }
            root.put("review", reviewArr);
            JSONArray bookmarkArr = new JSONArray();
            for (String qId : bookmarkedIds) {
                bookmarkArr.put(qId);
            }
            root.put("bookmarks", bookmarkArr);
            JSONArray visitedArr = new JSONArray();
            for (String qId : visitedIds) {
                visitedArr.put(qId);
            }
            root.put("visited", visitedArr);
            JSONObject times = new JSONObject();
            for (Map.Entry<String, Integer> entry : perQuestionSeconds.entrySet()) {
                times.put(entry.getKey(), entry.getValue());
            }
            root.put("times", times);
            JSONObject firstPicksJson = new JSONObject();
            for (Map.Entry<String, String> entry : firstSelectedAnswers.entrySet()) {
                firstPicksJson.put(entry.getKey(), entry.getValue());
            }
            root.put("firstPicks", firstPicksJson);
            JSONObject elimJson = new JSONObject();
            for (Map.Entry<String, Set<String>> entry : eliminatedOptions.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    JSONArray ea = new JSONArray();
                    for (String l : entry.getValue()) ea.put(l);
                    elimJson.put(entry.getKey(), ea);
                }
            }
            root.put("eliminated", elimJson);

            ApplicationLoader.applicationContext.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(draftKey(), root.toString())
                    .apply();
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to save attempt draft", ignored);
        }
    }

    private void restoreDraftAnswers() {
        try {
            if (ApplicationLoader.applicationContext == null) return;
            String raw = ApplicationLoader.applicationContext.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                    .getString(draftKey(), "");
            if (raw.isEmpty()) return;
            JSONObject root = new JSONObject(raw);
            String savedAttemptId = root.optString("clientAttemptId", "");
            if (!clientAttemptId.isEmpty() && !savedAttemptId.isEmpty() && !clientAttemptId.equals(savedAttemptId)) {
                return;
            }
            JSONObject picks = root.optJSONObject("picks");
            if (picks != null && picks.names() != null) {
                JSONArray names = picks.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    String v = picks.optString(k, "");
                    if (!TextUtils.isEmpty(v) && !"null".equalsIgnoreCase(v)) {
                        selectedAnswers.put(k, v);
                    }
                }
            }
            JSONArray reviewArr = root.optJSONArray("review");
            if (reviewArr != null) {
                for (int i = 0; i < reviewArr.length(); i++) {
                    String rid = reviewArr.optString(i, "");
                    if (!TextUtils.isEmpty(rid) && !"null".equalsIgnoreCase(rid)) {
                        markedForReview.add(rid);
                    }
                }
            }
            JSONArray bookmarkArr = root.optJSONArray("bookmarks");
            if (bookmarkArr != null) {
                for (int i = 0; i < bookmarkArr.length(); i++) {
                    String bid = bookmarkArr.optString(i, "");
                    if (!TextUtils.isEmpty(bid) && !"null".equalsIgnoreCase(bid)) {
                        bookmarkedIds.add(bid);
                    }
                }
            }
            JSONArray visitedArr = root.optJSONArray("visited");
            if (visitedArr != null) {
                for (int i = 0; i < visitedArr.length(); i++) {
                    String vid = visitedArr.optString(i, "");
                    if (!TextUtils.isEmpty(vid) && !"null".equalsIgnoreCase(vid)) {
                        visitedIds.add(vid);
                    }
                }
            }
            JSONObject times = root.optJSONObject("times");
            if (times != null && times.names() != null) {
                JSONArray names = times.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    perQuestionSeconds.put(k, Math.max(0, times.optInt(k, 0)));
                }
            }
            JSONObject firstPicksJson = root.optJSONObject("firstPicks");
            if (firstPicksJson != null && firstPicksJson.names() != null) {
                JSONArray names = firstPicksJson.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    String v = firstPicksJson.optString(k, "");
                    if (!TextUtils.isEmpty(v) && !"null".equalsIgnoreCase(v)) {
                        firstSelectedAnswers.put(k, v);
                    }
                }
            }
            JSONObject elimJson = root.optJSONObject("eliminated");
            if (elimJson != null && elimJson.names() != null) {
                JSONArray names = elimJson.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    JSONArray arr = elimJson.optJSONArray(k);
                    if (arr != null) {
                        Set<String> set = new HashSet<>();
                        for (int j = 0; j < arr.length(); j++) {
                            String l = arr.optString(j, "").trim().toUpperCase(Locale.US);
                            if (!l.isEmpty() && !"E".equals(l)) set.add(l);
                        }
                        if (!set.isEmpty()) eliminatedOptions.put(k, set);
                    }
                }
            }
            int idx = root.optInt("currentQuestionIdx", 0);
            if (idx >= 0 && idx < allQuestions.size()) {
                currentQuestionIdx = idx;
            }
            int savedMaxIdx = root.optInt("furthestRevealedGlobalIdx", idx);
            if (savedMaxIdx >= 0 && savedMaxIdx < allQuestions.size()) {
                savedFurthestGlobalIdx = Math.max(idx, savedMaxIdx);
            } else {
                savedFurthestGlobalIdx = Math.max(0, currentQuestionIdx);
            }
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to restore attempt draft", ignored);
        }
    }

    private void clearSavedDraft() {
        try {
            EveExamRepository.getInstance().clearAttemptLanguage(attemptKey);
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to clear attempt language", ignored);
        }
        try {
            if (ApplicationLoader.applicationContext == null) return;
            ApplicationLoader.applicationContext.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(draftKey())
                    .apply();
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to remove attempt draft", ignored);
        }
    }

    private final class QuestionPagerAdapter extends RecyclerView.Adapter<QuestionPagerAdapter.PageHolder> {

        @NonNull
        @Override
        public PageHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            ScrollView scrollView = new ScrollView(context);
            scrollView.setFillViewport(true);
            scrollView.setClipToPadding(false);
            scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            scrollView.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            LinearLayout pageContent = new LinearLayout(context);
            pageContent.setOrientation(LinearLayout.VERTICAL);
            pageContent.setPadding(dp(16), dp(12), dp(16), dp(24));
            scrollView.addView(pageContent, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

            LinearLayout metaRow = new LinearLayout(context);
            metaRow.setOrientation(LinearLayout.HORIZONTAL);
            metaRow.setGravity(Gravity.CENTER_VERTICAL);
            pageContent.addView(metaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            ImageView timerIcon = new ImageView(context);
            timerIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            timerIcon.setImageResource(R.drawable.msg_mini_autodelete_timer);
            metaRow.addView(timerIcon, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));

            TextView perQuestionTimerView = new TextView(context);
            perQuestionTimerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            perQuestionTimerView.setTypeface(AndroidUtilities.bold());
            perQuestionTimerView.setSingleLine(true);
            perQuestionTimerView.setText("0:00");
            metaRow.addView(perQuestionTimerView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            TextView topicView = new TextView(context);
            topicView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            topicView.setSingleLine(true);
            topicView.setEllipsize(TextUtils.TruncateAt.END);
            metaRow.addView(topicView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 6, 0, 6, 0));

            ImageView bookmarkBtn = new ImageView(context);
            bookmarkBtn.setScaleType(ImageView.ScaleType.CENTER);
            bookmarkBtn.setImageResource(R.drawable.outline_saved_24);
            bookmarkBtn.setContentDescription(LocaleController.getString(R.string.EveBookmark));
            metaRow.addView(bookmarkBtn, LayoutHelper.createLinear(48, 48, Gravity.CENTER_VERTICAL));

            ImageView reportBtn = new ImageView(context);
            reportBtn.setScaleType(ImageView.ScaleType.CENTER);
            reportBtn.setImageResource(R.drawable.msg_report);
            reportBtn.setContentDescription(LocaleController.getString(R.string.EveReportQuestion));
            metaRow.addView(reportBtn, LayoutHelper.createLinear(48, 48, Gravity.CENTER_VERTICAL));

            TextView questionHeadingView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            questionHeadingView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17.5f);
            questionHeadingView.setTypeface(AndroidUtilities.bold());
            questionHeadingView.setLineSpacing(dp(5), 1f);
            pageContent.addView(questionHeadingView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            ImageView questionImageView = new ImageView(context);
            questionImageView.setAdjustViewBounds(true);
            questionImageView.setMaxHeight(dp(260));
            questionImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            questionImageView.setVisibility(View.GONE);
            questionImageView.setContentDescription("Question diagram (tap to zoom)");
            pageContent.addView(questionImageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

            LinearLayout[] optionTiles = new LinearLayout[5];
            RadioButton[] optionRadios = new RadioButton[5];
            TextView[] optionTexts = new TextView[5];
            ButtonBounce[] optionBounces = new ButtonBounce[5];

            for (int i = 0; i < 5; i++) {
                LinearLayout tile = new LinearLayout(context);
                tile.setOrientation(LinearLayout.HORIZONTAL);
                tile.setGravity(Gravity.CENTER_VERTICAL);
                tile.setMinimumHeight(dp(56));
                tile.setPadding(dp(14), dp(14), dp(14), dp(14));
                tile.setClickable(true);
                tile.setFocusable(true);
                if (i == 4 && !omrFifthOptionEnabled) {
                    tile.setVisibility(View.GONE);
                }

                RadioButton radio = new RadioButton(context);
                radio.setSize(dp(20));
                tile.addView(radio, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                TextView optText = EveAnimatedEmojiHelper.createEmojiTextView(context);
                optText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
                optText.setLineSpacing(dp(3), 1f);
                tile.addView(optText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

                ButtonBounce bounce = new ButtonBounce(tile);
                bounce.setAdditionalInvalidate(() -> {
                    float s = bounce.getScale(0.015f);
                    tile.setScaleX(s);
                    tile.setScaleY(s);
                });
                tile.setOnTouchListener((v, event) -> {
                    int act = event.getActionMasked();
                    if (act == MotionEvent.ACTION_DOWN) {
                        bounce.setPressed(true);
                    } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                        bounce.setPressed(false);
                    }
                    return false;
                });

                optionTiles[i] = tile;
                optionRadios[i] = radio;
                optionTexts[i] = optText;
                optionBounces[i] = bounce;
                pageContent.addView(tile, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));
            }

            LinearLayout tutorBox = new LinearLayout(context);
            tutorBox.setOrientation(LinearLayout.VERTICAL);
            tutorBox.setPadding(dp(14), dp(12), dp(14), dp(12));
            tutorBox.setVisibility(View.GONE);
            TextView tutorStatusTv = new TextView(context);
            tutorStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            tutorStatusTv.setTypeface(AndroidUtilities.bold());
            tutorBox.addView(tutorStatusTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
            TextView tutorBodyTv = EveAnimatedEmojiHelper.createEmojiTextView(context);
            tutorBodyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            tutorBodyTv.setLineSpacing(dp(3), 1f);
            tutorBox.addView(tutorBodyTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
            ImageView tutorImageView = new ImageView(context);
            tutorImageView.setAdjustViewBounds(true);
            tutorImageView.setMaxHeight(dp(240));
            tutorImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            tutorImageView.setVisibility(View.GONE);
            tutorImageView.setContentDescription("Explanation diagram (tap to zoom)");
            tutorBox.addView(tutorImageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            pageContent.addView(tutorBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 8));

            PageHolder holder = new PageHolder(
                    scrollView, timerIcon, perQuestionTimerView, topicView,
                    bookmarkBtn, reportBtn, questionHeadingView, questionImageView,
                    optionTiles, optionRadios, optionTexts,
                    tutorBox, tutorStatusTv, tutorBodyTv, tutorImageView);

            bookmarkBtn.setOnClickListener(v -> {
                EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                if (bound != null) {
                    toggleBookmarkForQuestion(bound.id);
                }
            });
            reportBtn.setOnClickListener(v -> {
                EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                if (bound != null) {
                    showReportQuestionDialog(bound);
                }
            });
            for (int i = 0; i < 5; i++) {
                final String letter = OPTION_LETTERS_OMR[i];
                optionTiles[i].setOnClickListener(v -> {
                    EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                    if (bound != null) {
                        selectOptionForQuestion(bound.id, letter);
                    }
                });
                if (i < 4) {
                    optionTiles[i].setOnLongClickListener(v -> {
                        EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                        if (bound != null) {
                            toggleEliminateOption(bound.id, letter, v);
                            return true;
                        }
                        return false;
                    });
                }
            }
            return holder;
        }

        @Override
        public void onBindViewHolder(@NonNull PageHolder holder, int position) {
            holder.bind(position, true);
        }

        @Override
        public void onBindViewHolder(@NonNull PageHolder holder, int position, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty()) {
                holder.bind(position, false);
            } else {
                holder.bind(position, true);
            }
        }

        @Override
        public int getItemCount() {
            return filteredIndices.size();
        }

        final class PageHolder extends RecyclerView.ViewHolder {
            final ScrollView scrollView;
            final ImageView timerIcon;
            final TextView perQuestionTimerView;
            final TextView topicView;
            final ImageView bookmarkBtn;
            final ImageView reportBtn;
            final TextView questionHeadingView;
            final ImageView questionImageView;
            final LinearLayout[] optionTiles;
            final RadioButton[] optionRadios;
            final TextView[] optionTexts;
            final LinearLayout tutorBox;
            final TextView tutorStatusTv;
            final TextView tutorBodyTv;
            final ImageView tutorImageView;

            String boundQuestionId = "";
            int boundGlobalIdx = -1;

            PageHolder(
                    ScrollView scrollView,
                    ImageView timerIcon,
                    TextView perQuestionTimerView,
                    TextView topicView,
                    ImageView bookmarkBtn,
                    ImageView reportBtn,
                    TextView questionHeadingView,
                    ImageView questionImageView,
                    LinearLayout[] optionTiles,
                    RadioButton[] optionRadios,
                    TextView[] optionTexts,
                    LinearLayout tutorBox,
                    TextView tutorStatusTv,
                    TextView tutorBodyTv,
                    ImageView tutorImageView) {
                super(scrollView);
                this.scrollView = scrollView;
                this.timerIcon = timerIcon;
                this.perQuestionTimerView = perQuestionTimerView;
                this.topicView = topicView;
                this.bookmarkBtn = bookmarkBtn;
                this.reportBtn = reportBtn;
                this.questionHeadingView = questionHeadingView;
                this.questionImageView = questionImageView;
                this.optionTiles = optionTiles;
                this.optionRadios = optionRadios;
                this.optionTexts = optionTexts;
                this.tutorBox = tutorBox;
                this.tutorStatusTv = tutorStatusTv;
                this.tutorBodyTv = tutorBodyTv;
                this.tutorImageView = tutorImageView;
            }

            @Nullable
            EveExamModels.TestQuestion resolveActiveBoundQuestion() {
                int adapterPos = getAdapterPosition();
                if (adapterPos == RecyclerView.NO_POSITION || adapterPos < 0 || adapterPos >= filteredIndices.size()) {
                    return null;
                }
                int gIdx = filteredIndices.get(adapterPos);
                if (gIdx < 0 || gIdx >= allQuestions.size()) {
                    return null;
                }
                EveExamModels.TestQuestion q = allQuestions.get(gIdx);
                if (q == null || !q.id.equals(boundQuestionId)) {
                    return null;
                }
                return q;
            }

            void bind(int position, boolean resetScroll) {
                if (position < 0 || position >= filteredIndices.size()) {
                    return;
                }
                int globalIdx = filteredIndices.get(position);
                if (globalIdx < 0 || globalIdx >= allQuestions.size()) {
                    return;
                }
                EveExamModels.TestQuestion q = allQuestions.get(globalIdx);
                if (q == null) {
                    return;
                }
                boolean sameQuestion = q.id.equals(boundQuestionId);
                this.boundQuestionId = q.id;
                this.boundGlobalIdx = globalIdx;

                Theme.ResourcesProvider rp = getResourceProvider();
                int white = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
                int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                int selector = Theme.getColor(Theme.key_listSelector, rp);

                scrollView.setBackgroundColor(white);
                timerIcon.setColorFilter(new PorterDuffColorFilter(grayText, PorterDuff.Mode.MULTIPLY));
                perQuestionTimerView.setTextColor(grayText);
                perQuestionTimerView.setText(formatPerQuestionTime(getLiveSecondsForQuestion(q.id)));

                String cleanTopic = !TextUtils.isEmpty(q.topic) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(q.topic) : "";
                topicView.setTextColor(grayText);
                topicView.setText(cleanTopic.isEmpty() ? "" : ("\u2022  " + cleanTopic));

                bookmarkBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
                reportBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
                reportBtn.setColorFilter(new PorterDuffColorFilter(grayText, PorterDuff.Mode.MULTIPLY));

                questionHeadingView.setTextColor(black);
                EveAnimatedEmojiHelper.bindText(questionHeadingView, "Q" + q.number + ". " + q.getQuestionText(preferHindi));
                bindDiagramImage(EveTestPlayerFragment.this, questionImageView, q.imageUrl);

                for (int i = 0; i < 4; i++) {
                    String letter = OPTION_LETTERS[i];
                    optionTexts[i].setTextColor(black);
                    EveAnimatedEmojiHelper.bindText(optionTexts[i], letter + ". " + q.getOptionText(letter, preferHindi));
                }
                if (optionTiles.length > 4) {
                    if (omrFifthOptionEnabled) {
                        optionTiles[4].setVisibility(View.VISIBLE);
                        optionTexts[4].setTextColor(grayText);
                        optionTexts[4].setText(preferHindi
                                ? "E. \u092a\u094d\u0930\u0936\u094d\u0928 \u0939\u0932 \u0928\u0939\u0940\u0902 \u0915\u093f\u092f\u093e (Question Not Attempted \u2022 0 penalty)"
                                : "E. Question Not Attempted (OMR 5th Option \u2022 0 penalty)");
                    } else {
                        optionTiles[4].setVisibility(View.GONE);
                    }
                }

                updateSelectionAndActions(false);
                if (resetScroll && !sameQuestion) {
                    scrollView.scrollTo(0, 0);
                }
            }

            void updateSelectionAndActions(boolean animateRadio) {
                EveExamModels.TestQuestion q = (boundGlobalIdx >= 0 && boundGlobalIdx < allQuestions.size())
                        ? allQuestions.get(boundGlobalIdx)
                        : null;
                if (q == null || !q.id.equals(boundQuestionId)) {
                    return;
                }
                Theme.ResourcesProvider rp = getResourceProvider();
                int white = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
                int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
                int selectionGreen = Theme.getColor(Theme.key_color_green, rp);
                int divider = Theme.getColor(Theme.key_divider, rp);
                int selector = Theme.getColor(Theme.key_listSelector, rp);

                boolean bookmarked = bookmarkedIds.contains(q.id);
                bookmarkBtn.setImageResource(bookmarked ? R.drawable.msg_saved : R.drawable.outline_saved_24);
                bookmarkBtn.setColorFilter(new PorterDuffColorFilter(bookmarked ? accent : grayText, PorterDuff.Mode.MULTIPLY));
                bookmarkBtn.setContentDescription(LocaleController.getString(bookmarked ? R.string.EveBookmarked : R.string.EveBookmark));

                String picked = selectedAnswers.get(q.id);
                Set<String> elimSet = eliminatedOptions.get(q.id);
                EveExamModels.TutorCheckResult tutorRes = tutorMode ? tutorResults.get(q.id) : null;
                int redCol = Theme.getColor(Theme.key_color_red, rp);
                int limit = omrFifthOptionEnabled && optionTiles.length > 4 ? 5 : 4;
                for (int i = 0; i < limit; i++) {
                    String letter = OPTION_LETTERS_OMR[i];
                    boolean isPicked = letter.equalsIgnoreCase(picked);
                    boolean isEliminated = i < 4 && !isPicked && elimSet != null && elimSet.contains(letter);
                    int activeCol = (i == 4) ? accent : selectionGreen;
                    boolean highlightCorrect = tutorRes != null && letter.equalsIgnoreCase(tutorRes.correctAnswer);
                    boolean highlightWrong = tutorRes != null && isPicked && !tutorRes.isCorrect;
                    if (highlightCorrect) {
                        activeCol = selectionGreen;
                    } else if (highlightWrong) {
                        activeCol = redCol;
                    }
                    boolean tinted = isPicked || highlightCorrect;
                    int fillColor = tinted ? Theme.multAlpha(activeCol, 0.12f) : white;
                    int strokeColor = tinted ? activeCol : Theme.multAlpha(divider, 0.9f);
                    int strokeWidth = tinted ? Math.max(2, dp(1.8f)) : Math.max(1, dp(1f));
                    optionTiles[i].setBackground(createRoundedBorderSelectorDrawable(
                            dp(12), fillColor, strokeColor, strokeWidth, selector));

                    optionRadios[i].setColor(grayText, activeCol);
                    optionRadios[i].setChecked(isPicked, animateRadio);
                    optionTexts[i].setTextColor(highlightWrong ? redCol : (highlightCorrect ? selectionGreen : ((i == 4 && !isPicked) ? grayText : black)));
                    int flags = optionTexts[i].getPaintFlags();
                    if (isEliminated) {
                        optionTexts[i].setPaintFlags(flags | Paint.STRIKE_THRU_TEXT_FLAG);
                        optionTiles[i].setAlpha(0.45f);
                    } else {
                        optionTexts[i].setPaintFlags(flags & ~Paint.STRIKE_THRU_TEXT_FLAG);
                        optionTiles[i].setAlpha(1.0f);
                    }
                }
                if (tutorMode && tutorInFlight.contains(q.id)) {
                    tutorBox.setVisibility(View.VISIBLE);
                    tutorBox.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.10f)));
                    tutorStatusTv.setTextColor(accent);
                    tutorStatusTv.setText("Checking answer...");
                    tutorBodyTv.setVisibility(View.GONE);
                    tutorImageView.setVisibility(View.GONE);
                } else if (tutorRes != null) {
                    int tCol = tutorRes.isCorrect ? selectionGreen : redCol;
                    tutorBox.setVisibility(View.VISIBLE);
                    tutorBox.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(tCol, 0.10f)));
                    tutorStatusTv.setTextColor(tCol);
                    tutorStatusTv.setText(tutorRes.isCorrect
                            ? "Correct! (" + tutorRes.correctAnswer + ")"
                            : "Incorrect • Correct answer is " + tutorRes.correctAnswer);
                    tutorBodyTv.setVisibility(View.VISIBLE);
                    tutorBodyTv.setTextColor(black);
                    if (tutorRes.explanationsLocked) {
                        tutorBodyTv.setText("Detailed explanation is locked for free accounts. Upgrade to EVE Premium to unlock solutions.");
                        tutorImageView.setVisibility(View.GONE);
                    } else {
                        String exp = tutorRes.getLocalizedExplanation(preferHindi);
                        EveAnimatedEmojiHelper.bindText(tutorBodyTv, !exp.trim().isEmpty()
                                ? exp
                                : "No detailed explanation available for this question.");
                        bindDiagramImage(EveTestPlayerFragment.this, tutorImageView, tutorRes.explanationImageUrl);
                    }
                } else {
                    tutorBox.setVisibility(View.GONE);
                }
            }
        }
    }

    private final class PaletteAdapter extends RecyclerView.Adapter<PaletteAdapter.Holder> {

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView tv = new TextView(parent.getContext());
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tv.setTypeface(Typeface.DEFAULT);
            int size = dp(36);
            int margin = dp(4);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(size, size);
            lp.setMargins(margin, margin, margin, margin);
            tv.setLayoutParams(lp);
            return new Holder(tv);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            if (position < 0 || position >= filteredIndices.size()) {
                return;
            }
            Theme.ResourcesProvider rp = getResourceProvider();
            int globalIdx = filteredIndices.get(position);
            if (globalIdx < 0 || globalIdx >= allQuestions.size()) {
                return;
            }
            EveExamModels.TestQuestion q = allQuestions.get(globalIdx);
            TextView tv = (TextView) holder.itemView;
            tv.setText(String.valueOf(q.number));

            boolean current = globalIdx == currentQuestionIdx;
            boolean answered = !TextUtils.isEmpty(selectedAnswers.get(q.id));
            boolean review = markedForReview.contains(q.id);
            boolean visited = visitedIds.contains(q.id);
            DetailedPaletteState state = resolveDetailedPaletteState(answered, review, visited);

            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int buttonText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            int divider = Theme.getColor(Theme.key_divider, rp);
            int fillColor;
            int textColor;
            int strokeColor = 0;
            int strokeWidth = 0;

            if (state == DetailedPaletteState.ANSWERED_AND_MARKED || state == DetailedPaletteState.MARKED) {
                fillColor = resolveMarkedReviewColor(rp);
                textColor = buttonText;
            } else if (state == DetailedPaletteState.ANSWERED) {
                fillColor = Theme.getColor(Theme.key_color_green, rp);
                textColor = buttonText;
            } else if (state == DetailedPaletteState.VISITED) {
                fillColor = Theme.multAlpha(accent, 0.14f);
                textColor = accent;
                strokeColor = Theme.multAlpha(accent, 0.45f);
                strokeWidth = Math.max(1, dp(1f));
            } else {
                fillColor = Theme.getColor(Theme.key_windowBackgroundGray, rp);
                textColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                strokeColor = Theme.multAlpha(divider, 0.7f);
                strokeWidth = Math.max(1, dp(1f));
            }

            tv.setTypeface(current ? AndroidUtilities.bold() : Typeface.DEFAULT);
            tv.setTextColor(textColor);
            tv.setBackground(createRoundedBorderSelectorDrawable(
                    dp(18), fillColor, strokeColor, strokeWidth, Theme.getColor(Theme.key_listSelector, rp)));

            tv.animate().cancel();
            if (position == pendingRevealAnimatePos) {
                pendingRevealAnimatePos = -1;
                tv.setAlpha(0f);
                tv.setTranslationY(dp(4));
                tv.setScaleX(0.92f);
                tv.setScaleY(0.92f);
                tv.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(320)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .start();
            } else {
                tv.setAlpha(1f);
                tv.setTranslationY(0f);
                tv.setScaleX(1f);
                tv.setScaleY(1f);
            }

            tv.setOnClickListener(v -> jumpToFilteredQuestion(globalIdx, false));
        }

        @Override
        public int getItemCount() {
            if (filteredIndices.isEmpty()) {
                return 0;
            }
            return Math.min(filteredIndices.size(), furthestRevealedPos + 1);
        }

        final class Holder extends RecyclerView.ViewHolder {
            Holder(@NonNull View itemView) {
                super(itemView);
            }
        }
    }

    private static final class CircularTimerView extends View {
        private final Theme.ResourcesProvider resourcesProvider;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private int secondsLeft = 0;
        private int totalSeconds = 1;
        private String formattedTime = "00:00";
        private boolean showCenterText = true;

        CircularTimerView(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.resourcesProvider = rp;
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(dp(2.5f));
            progressPaint.setStyle(Paint.Style.STROKE);
            progressPaint.setStrokeCap(Paint.Cap.ROUND);
            progressPaint.setStrokeWidth(dp(2.5f));
            textPaint.setTypeface(AndroidUtilities.bold());
            textPaint.setTextSize(dp(10.5f));
            textPaint.setTextAlign(Paint.Align.CENTER);
            updateColors();
        }

        void setShowCenterText(boolean show) {
            this.showCenterText = show;
            invalidate();
        }

        void updateColors() {
            boolean low = isLowTimeWarning(secondsLeft, totalSeconds);
            int color = low
                    ? Theme.getColor(Theme.key_text_RedRegular, resourcesProvider)
                    : Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider);
            progressPaint.setColor(color);
            trackPaint.setColor(Theme.multAlpha(color, 0.22f));
            textPaint.setColor(low ? color : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            invalidate();
        }

        void setTime(int leftSec, int totalSec) {
            this.secondsLeft = Math.max(0, leftSec);
            this.totalSeconds = Math.max(1, totalSec);
            this.formattedTime = formatCountdownTime(this.secondsLeft);
            updateColors();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float pad = dp(2.5f);
            if (w <= pad * 2f || h <= pad * 2f) {
                return;
            }
            float size = Math.min(w, h);
            arcRect.set((w - size) * 0.5f + pad, (h - size) * 0.5f + pad, (w + size) * 0.5f - pad, (h + size) * 0.5f - pad);
            canvas.drawArc(arcRect, 0f, 360f, false, trackPaint);
            float sweep = Math.max(0f, Math.min(360f, (secondsLeft * 360f) / totalSeconds));
            canvas.drawArc(arcRect, -90f, sweep, false, progressPaint);
            if (showCenterText) {
                Paint.FontMetrics fm = textPaint.getFontMetrics();
                float cy = h * 0.5f - (fm.ascent + fm.descent) * 0.5f;
                canvas.drawText(formattedTime, w * 0.5f, cy, textPaint);
            }
        }
    }
}
