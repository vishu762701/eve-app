package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminExamDetailFragment;
import org.telegram.ui.eve.admin.EveAdminExamPromptFragment;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveAuthManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clean Telegram Chat-List screen for Exam & Mock Tests with animated avatar header,
 * visible Full Mocks | Topic-Wise | PYQ pill tabs, topic-named grouped rows, search,
 * overflow menu, Admin {@code +} & long-press menus, and edge-to-edge {@link EveExamChatRowCell} rows.
 */
public class EveExamTestsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 2;
    private static final int MENU_ADMIN_ADD = 3;
    private static final int SUB_LEADERBOARD = 101;
    private static final int SUB_HISTORY = 102;
    private static final int SUB_EXAM_INFO = 104;
    private static final int SUB_DOWNLOAD_SYLLABUS = 105;
    private static final int SUB_MANAGE_EXAM = 106;
    private static final int SUB_ASSEMBLE_BANK = 108;
    private static final int SUB_CREATE_WITH_GEMINI = 109;

    public static final int TEST_FILTER_ALL = 0;
    public static final int TEST_FILTER_FULL = 1;
    public static final int TEST_FILTER_TOPIC = 2;
    public static final int TEST_FILTER_PYQ = 3;

    private static final int ID_LEADERBOARD_PREVIEW = 150;
    private static final int ID_EXAM_BANNER_SLOT = 151;
    private static final int ID_RETRY = 200;
    private static final int BASE_TEST_ID = 100_000;

    private final EveExamModels.ExamSummary exam;
    private String currentUid = "";
    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    @Nullable
    private SizeNotifierFrameLayout chatRoot;
    private SimpleActionBarMenuItem searchItem;
    private SimpleActionBarMenuItem adminAddItem;
    @Nullable
    private FrameLayout tabsContainer;
    @Nullable
    private ViewPagerFixed.TabsView tabsView;
    @Nullable
    private ViewPagerFixed viewPager;
    @Nullable
    private StickerEmptyView errorEmptyView;
    private final Map<Integer, UniversalRecyclerView> tabListViews = new HashMap<>();
    private final Map<Integer, List<EveExamModels.GeneratedTestSummary>> filteredByKind = new HashMap<>();
    private final Map<Integer, List<TopicTestGroup>> groupedTopicsByKind = new HashMap<>();
    private final List<String> visibleTabLabels = new ArrayList<>();
    private int lastActionBarBottomPx = 0;
    private int lastNavBarInsetPx = 0;
    private int loadTestsSeq = 0;
    @Nullable
    private Runnable loadTestsTimeoutRunnable;
    @Nullable
    private EveAdminUiChrome.AvatarHeaderHandle avatarHeader;
    @Nullable
    private EveHomeBannerCarouselView examBannerCarousel;
    private List<org.telegram.ui.eve.admin.EveAdminModels.BannerItem> examBanners = Collections.emptyList();
    private List<EveExamModels.GeneratedTestSummary> tests = Collections.emptyList();
    private final List<EveExamModels.GeneratedTestSummary> liveTests = new ArrayList<>();
    private final List<EveExamModels.GeneratedTestSummary> filteredTests = new ArrayList<>();
    private final List<TopicTestGroup> groupedTopicRows = new ArrayList<>();
    private final Map<String, EveExamModels.AttemptResult> latestAttemptsByKey = new HashMap<>();
    private final Map<String, EveExamModels.AttemptSessionSummary> activeSessionsByKey = new HashMap<>();
    @Nullable
    private EveExamModels.LeaderboardBundle leaderboardBundle;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorMessage = "";
    private String searchQuery = "";
    private int testKindFilter = TEST_FILTER_ALL;
    private final List<Integer> visibleTabFilters = new ArrayList<>();
    private boolean userPickedTab = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::loadAll);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::runInitialRefresh);

    public static final class TopicTestGroup {
        public final String topicKey;
        public final String topicTitle;
        public final List<EveExamModels.GeneratedTestSummary> parts;
        public final int doneCount;

        public TopicTestGroup(
                String topicKey,
                String topicTitle,
                List<EveExamModels.GeneratedTestSummary> parts,
                int doneCount) {
            this.topicKey = topicKey != null ? topicKey : "";
            this.topicTitle = topicTitle != null ? topicTitle : "";
            this.parts = parts != null ? Collections.unmodifiableList(new ArrayList<>(parts)) : Collections.emptyList();
            this.doneCount = Math.max(0, doneCount);
        }

        public boolean isMultiPart() {
            return parts.size() > 1;
        }
    }

    @NonNull
    public static String resolveCleanTopicName(@NonNull EveExamModels.GeneratedTestSummary test) {
        if (!TextUtils.isEmpty(test.topicTitle)) {
            return test.topicTitle.trim();
        }
        String display = test.getDisplayTitle().trim();
        String strippedPart = display.replaceFirst("\\s+[\\u2014-]\\s+Part\\s+\\d+\\s*$", "").trim();
        if (!strippedPart.isEmpty()) {
            return strippedPart;
        }
        return !display.isEmpty() ? display : "Topic Practice";
    }

    @NonNull
    public static String getTopicPartDifficultyLabel(int partNumber) {
        if (partNumber <= 1) return "Foundation";
        if (partNumber == 2) return "Exam-Level";
        return "Deep";
    }

    @NonNull
    public static List<TopicTestGroup> groupTopicTests(
            @Nullable List<EveExamModels.GeneratedTestSummary> topicTests,
            @Nullable Map<String, EveExamModels.AttemptResult> attemptsByKey,
            @Nullable String examId) {
        if (topicTests == null || topicTests.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, List<EveExamModels.GeneratedTestSummary>> byKey = new LinkedHashMap<>();
        Map<String, String> titleByKey = new LinkedHashMap<>();
        for (EveExamModels.GeneratedTestSummary t : topicTests) {
            if (t == null || !t.isTopicWise()) continue;
            String cleanName = resolveCleanTopicName(t);
            String key = !TextUtils.isEmpty(t.topicId) ? ("id:" + t.topicId.trim()) : ("name:" + cleanName.toLowerCase(Locale.US));
            List<EveExamModels.GeneratedTestSummary> bucket = byKey.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                byKey.put(key, bucket);
                titleByKey.put(key, cleanName);
            }
            bucket.add(t);
        }
        List<TopicTestGroup> groups = new ArrayList<>();
        String resolvedExamId = examId != null ? examId : "";
        for (Map.Entry<String, List<EveExamModels.GeneratedTestSummary>> entry : byKey.entrySet()) {
            List<EveExamModels.GeneratedTestSummary> parts = entry.getValue();
            Collections.sort(parts, NATURAL_TEST_COMPARATOR);
            int done = 0;
            if (attemptsByKey != null) {
                for (EveExamModels.GeneratedTestSummary p : parts) {
                    String aKey = EveExamModels.buildAttemptKey(!resolvedExamId.isEmpty() ? resolvedExamId : p.examId, p.id);
                    if (attemptsByKey.containsKey(aKey)) {
                        done++;
                    }
                }
            }
            groups.add(new TopicTestGroup(entry.getKey(), titleByKey.get(entry.getKey()), parts, done));
        }
        return groups;
    }

    @NonNull
    public static String buildTopicGroupSubtitle(
            @NonNull TopicTestGroup group,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable Map<String, EveExamModels.AttemptResult> attemptsByKey) {
        return buildTopicGroupSubtitle(group, exam, attemptsByKey, null);
    }

    @NonNull
    public static String buildTopicGroupSubtitle(
            @NonNull TopicTestGroup group,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable Map<String, EveExamModels.AttemptResult> attemptsByKey,
            @Nullable Map<String, EveExamModels.AttemptSessionSummary> sessionsByKey) {
        if (group.parts.isEmpty()) return "";
        if (!group.isMultiPart()) {
            EveExamModels.GeneratedTestSummary only = group.parts.get(0);
            int qs = only.questionCount > 0 ? only.questionCount : (exam != null ? exam.questionCount : 20);
            int mins = only.timeLimitMinutes > 0 ? only.timeLimitMinutes : Math.max(10, Math.round(qs * 0.75f));
            String base = qs + " Qs \u2022 " + mins + " min \u2022 " + getTopicPartDifficultyLabel(1);
            String resolvedExamId = exam != null ? exam.id : only.examId;
            if (!TextUtils.isEmpty(resolvedExamId)) {
                String aKey = EveExamModels.buildAttemptKey(resolvedExamId, only.id);
                if (sessionsByKey != null && sessionsByKey.containsKey(aKey)) {
                    return "In progress \u2022 " + base;
                }
                if (attemptsByKey != null && attemptsByKey.containsKey(aKey)) {
                    return "Completed \u2022 " + base;
                }
            }
            return base;
        }
        return group.parts.size() + " Parts \u2022 " + group.doneCount + "/" + group.parts.size() + " Done";
    }

    public static boolean hasTopicTests(@Nullable List<EveExamModels.GeneratedTestSummary> source) {
        if (source == null) return false;
        for (EveExamModels.GeneratedTestSummary t : source) {
            if (t != null && t.isTopicWise()) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasPyqTests(@Nullable List<EveExamModels.GeneratedTestSummary> source) {
        if (source == null) return false;
        for (EveExamModels.GeneratedTestSummary t : source) {
            if (t != null && t.isPyq()) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    public static String getTestKindFilterLabel(int filterMode) {
        if (filterMode == TEST_FILTER_FULL) return "Full Mocks";
        if (filterMode == TEST_FILTER_TOPIC) return "Topic-Wise";
        if (filterMode == TEST_FILTER_PYQ) return "PYQ";
        return "All Tests";
    }

    @NonNull
    public static List<EveExamModels.GeneratedTestSummary> filterTestsByKindAndQuery(
            @Nullable List<EveExamModels.GeneratedTestSummary> source,
            int filterMode,
            @Nullable String query) {
        List<EveExamModels.GeneratedTestSummary> out = new ArrayList<>();
        if (source == null) return out;
        String q = query != null ? query.trim().toLowerCase(Locale.US) : "";
        for (EveExamModels.GeneratedTestSummary t : source) {
            if (t == null) continue;
            if (filterMode == TEST_FILTER_FULL && (t.isTopicWise() || t.isPyq())) continue;
            if (filterMode == TEST_FILTER_TOPIC && !t.isTopicWise()) continue;
            if (filterMode == TEST_FILTER_PYQ && !t.isPyq()) continue;
            if (q.isEmpty()
                    || t.getDisplayTitle().toLowerCase(Locale.US).contains(q)
                    || t.testNumber.toLowerCase(Locale.US).contains(q)
                    || t.topicTitle.toLowerCase(Locale.US).contains(q)) {
                out.add(t);
            }
        }
        Collections.sort(out, NATURAL_TEST_COMPARATOR);
        return out;
    }

    public static final class SmartTestRowMeta {
        public final String subtitle;
        public final String badge;
        public final int badgeStyle;

        public SmartTestRowMeta(String subtitle, String badge, int badgeStyle) {
            this.subtitle = subtitle != null ? subtitle : "";
            this.badge = badge != null ? badge : "";
            this.badgeStyle = badgeStyle;
        }
    }

    public static SmartTestRowMeta buildSmartTestRowMeta(
            @NonNull EveExamModels.GeneratedTestSummary test,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.AttemptResult attempt,
            long nowMs) {
        return buildSmartTestRowMeta(test, exam, attempt, null, nowMs);
    }

    public static SmartTestRowMeta buildSmartTestRowMeta(
            @NonNull EveExamModels.GeneratedTestSummary test,
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.AttemptResult attempt,
            @Nullable EveExamModels.AttemptSessionSummary activeSession,
            long nowMs) {
        if (!test.isLive()) {
            int qCount = test.questionCount > 0 ? test.questionCount : (exam != null ? exam.questionCount : 0);
            String sub = qCount > 0 ? ("Draft \u2022 " + qCount + " Qs") : "Draft";
            return new SmartTestRowMeta(sub, "Draft", EveExamChatRowCell.BADGE_RED);
        }
        if (test.availableFromMs > nowMs) {
            SimpleDateFormat fmt = new SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault());
            return new SmartTestRowMeta(
                    "Opens " + fmt.format(new Date(test.availableFromMs)),
                    "Scheduled",
                    EveExamChatRowCell.BADGE_NEUTRAL);
        }
        if (activeSession != null) {
            return new SmartTestRowMeta(
                    "In progress \u2022 Tap to resume",
                    "Resume",
                    EveExamChatRowCell.BADGE_ORANGE);
        }
        if (attempt != null) {
            return new SmartTestRowMeta(
                    "Completed",
                    "Restart",
                    EveExamChatRowCell.BADGE_GREEN);
        }
        String unattemptedSub = (test.questionCount > 0 && exam != null && exam.questionCount > 0
                && test.questionCount != exam.questionCount)
                ? (test.questionCount + " Qs")
                : "";
        return new SmartTestRowMeta(unattemptedSub, "Start Test", EveExamChatRowCell.BADGE_BLUE);
    }

    private boolean isExamAdmin() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS);
    }

    public EveExamTestsFragment(EveExamModels.ExamSummary exam) {
        this.exam = exam;
        try {
            String uid = EveAuthManager.getInstance().getActiveUidSync();
            if (!TextUtils.isEmpty(uid)) {
                currentUid = uid;
            }
        } catch (Throwable ignored) {
        }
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
        UniversalRecyclerView active = tabListViews.get(testKindFilter);
        return active != null ? active : listView;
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
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) {
                simpleActionBar.closeSearchField();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        String title = exam != null && !exam.examName.isEmpty() ? exam.examName : "Exam";
        String subtitle = buildHeaderMetadataSubtitle();

        EveAdminUiChrome.Chrome setupChrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                title,
                subtitle,
                false,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == SUB_LEADERBOARD) {
                            String target = exam != null && !exam.id.isEmpty() ? exam.id : "overall";
                            String lbTitle = exam != null && !exam.examName.isEmpty() ? exam.examName : LocaleController.getString(R.string.EveLeaderboard);
                            EveAdminUiChrome.safePresentFragment(EveExamTestsFragment.this, new EveLeaderboardFragment(target, lbTitle));
                        } else if (id == SUB_HISTORY) {
                            EveAdminUiChrome.safePresentFragment(EveExamTestsFragment.this, new EveResultHistoryFragment());
                        } else if (id == SUB_EXAM_INFO) {
                            showExamInfoDialog();
                        } else if (id == SUB_DOWNLOAD_SYLLABUS) {
                            if (exam != null) {
                                EvePdfHelper.downloadSyllabusPdf(
                                        EveExamTestsFragment.this,
                                        exam.id,
                                        exam.examName,
                                        exam.syllabusUrl,
                                        exam.syllabusFileName
                                );
                            }
                        } else if (id == SUB_MANAGE_EXAM) {
                            openExamAdminDetail();
                        } else if (id == SUB_ASSEMBLE_BANK) {
                            assembleTestFromBankNow();
                        } else if (id == SUB_CREATE_WITH_GEMINI) {
                            String examId = exam != null ? exam.id : "";
                            String examName = exam != null ? exam.examName : "";
                            String officialUrl = "";
                            EveAdminModels.DashboardSnapshot snap = EveAdminRepository.getInstance().getCachedSnapshot();
                            if (snap != null && !TextUtils.isEmpty(examId)) {
                                for (EveAdminModels.AdminExamItem item : snap.exams) {
                                    if (item != null && examId.equals(item.id)) {
                                        officialUrl = item.officialSyllabusUrl;
                                        break;
                                    }
                                }
                            }
                            EveAdminExamPromptFragment.showCreateTestWithGeminiSheet(
                                    EveExamTestsFragment.this, examId, examName, officialUrl);
                        }
                    }
                },
                () -> applyCleanTheme()
        );
        chrome = setupChrome;
        chrome.setClipListBelowHeader(true);
        listView = setupChrome.listView;
        chatRoot = setupChrome.rootView;
        examBannerCarousel = new EveHomeBannerCarouselView(context, getResourceProvider());
        examBannerCarousel.setHostFragment(this);
        examBannerCarousel.setLayoutParams(new androidx.recyclerview.widget.RecyclerView.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshExamBanners(false);
        setupSwipeTabsPager(context, chrome);

        boolean examAdmin = isExamAdmin();
        if (simpleActionBar != null) {
            avatarHeader = EveAdminUiChrome.attachAvatarActionBarHeader(
                    context,
                    simpleActionBar,
                    examAdmin ? 132 : 92,
                    getResourceProvider());
            if (avatarHeader != null) {
                avatarHeader.setVerified(false);
                avatarHeader.update(
                        exam != null ? exam.id : "",
                        title,
                        subtitle,
                        exam != null ? exam.avatarUrl : "",
                        exam != null ? exam.avatarEmoji : "",
                        exam != null ? exam.avatarColor : -1);
                avatarHeader.setOnClickListener(v -> {
                    if (isExamAdmin()) {
                        openExamAdminDetail();
                    } else {
                        showExamInfoDialog();
                    }
                });
            }

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            if (examAdmin) {
                adminAddItem = menu.addItem(MENU_ADMIN_ADD, R.drawable.msg_add, getResourceProvider());
                adminAddItem.addSubItem(SUB_CREATE_WITH_GEMINI, R.drawable.msg_bot, "Create Test with Gemini");
                adminAddItem.addSubItem(SUB_MANAGE_EXAM, R.drawable.msg_settings, "Manage Exam");
                adminAddItem.addSubItem(SUB_ASSEMBLE_BANK, R.drawable.msg_list, "Assemble from Question Bank");
            }
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider());
            searchItem.setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                            applyFilter("");
                        }

                        @Override
                        public void onSearchCollapse() {
                            applyFilter("");
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString() : "";
                            applyFilter(next);
                        }
                    });
            searchItem.setSearchFieldHint("Search mock tests");

            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            if (exam == null || exam.enableLeaderboard) {
                moreItem.addSubItem(SUB_LEADERBOARD, R.drawable.msg_stats, LocaleController.getString(R.string.EveLeaderboard));
            }
            moreItem.addSubItem(SUB_HISTORY, R.drawable.msg_recent, LocaleController.getString(R.string.EveResultHistory));
            moreItem.addSubItem(SUB_EXAM_INFO, R.drawable.msg_info, "Exam Info");
            if (exam != null && exam.hasSyllabus()) {
                moreItem.addSubItem(SUB_DOWNLOAD_SYLLABUS, R.drawable.msg_view_file, "View Syllabus");
            }
        }

        applyCleanTheme();

        EveExamRepository repo = EveExamRepository.getInstance();
        hydrateAttemptHistory(repo.getCachedAttemptHistory());
        hydrateAttemptSessions(repo.getCachedAttemptSessions());
        if (exam != null && !TextUtils.isEmpty(exam.id)) {
            leaderboardBundle = repo.getCachedLeaderboard(exam.id);
        }
        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    private void runInitialRefresh() {
        if (destroyed) {
            return;
        }
        if (EveAdminConfig.isAdminAvailable() && EveAdminRepository.getInstance().getCachedSnapshot() == null) {
            EveAdminRepository.getInstance().loadDashboardAsync(new EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot>() {
                @Override
                public void onSuccess(EveAdminModels.DashboardSnapshot data) {
                    if (!destroyed) {
                        loadAll();
                    }
                }

                @Override
                public void onError(String message, int httpStatus) {
                }
            });
        }
        loadAll();
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    private void setupSwipeTabsPager(@NonNull Context context, @NonNull EveAdminUiChrome.Chrome setupChrome) {
        Theme.ResourcesProvider rp = getResourceProvider();
        visibleTabFilters.clear();
        visibleTabLabels.clear();
        boolean fullAllowed = exam == null || exam.enableFullTests;
        boolean topicAllowed = exam == null || exam.enableTopicTests;
        boolean pyqAllowed = exam == null || exam.enablePyqTests;
        if (fullAllowed) {
            visibleTabFilters.add(TEST_FILTER_FULL);
            visibleTabLabels.add("Full Mocks (0)");
        }
        if (topicAllowed) {
            visibleTabFilters.add(TEST_FILTER_TOPIC);
            visibleTabLabels.add("Topic-Wise (0)");
        }
        if (pyqAllowed) {
            visibleTabFilters.add(TEST_FILTER_PYQ);
            visibleTabLabels.add("PYQ (0)");
        }
        testKindFilter = visibleTabFilters.isEmpty() ? TEST_FILTER_ALL : visibleTabFilters.get(0);

        lastActionBarBottomPx = EveAdminUiChrome.resolveTabbedActionBarBottomPx(simpleActionBar, 0);

        // Hide the unused single base listView since each tab owns its own swipeable UniversalRecyclerView.
        setupChrome.setManageFadeExternally(true);
        if (listView != null) {
            listView.setVisibility(View.GONE);
        }

        boolean tabsInitiallyVisible = !visibleTabFilters.isEmpty();
        int initialTopPadding = EveAdminUiChrome.computeTabbedListTopPaddingPx(
                lastActionBarBottomPx, tabsInitiallyVisible);
        int[] allKinds = new int[] { TEST_FILTER_FULL, TEST_FILTER_TOPIC, TEST_FILTER_PYQ };
        for (int kind : allKinds) {
            UniversalRecyclerView pageList = EveAdminUiChrome.createCleanListView(
                    context,
                    getCurrentAccount(),
                    getClassGuid(),
                    (items, adapter) -> fillPageItems(kind, items, adapter),
                    (item, view, pos, x, y) -> onClickForKind(kind, item, view, pos, x, y),
                    (item, view, pos, x, y) -> onLongClickForKind(kind, item, view, pos, x, y),
                    rp);
            pageList.setCaptureSectionsDecoratorAllowed(false);
            if (pageList.adapter != null) {
                pageList.adapter.setApplyBackground(true);
                pageList.adapter.setHideAllDividers(false);
            }
            pageList.addItemDecoration(new EveAdminUiChrome.EdgeListDividerDecoration(rp));
            pageList.setClipToPadding(false);
            EveAdminUiChrome.applyTabbedPageListInsets(pageList, initialTopPadding, lastNavBarInsetPx);
            pageList.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            EveAdminUiChrome.configureSmoothItemAnimator(pageList);
            tabListViews.put(kind, pageList);
        }

        viewPager = new ViewPagerFixed(context, rp) {
            @Override
            protected void onTabPageSelected(int position) {
                onSwipeTabChanged(position);
            }

            @Override
            protected void onTabScrollEnd(int position) {
                onSwipeTabChanged(position);
            }
        };
        viewPager.setAdapter(new ViewPagerFixed.Adapter() {
            @Override
            public int getItemCount() {
                return visibleTabFilters.size();
            }

            @Override
            public int getItemId(int position) {
                return (position >= 0 && position < visibleTabFilters.size())
                        ? visibleTabFilters.get(position)
                        : position;
            }

            @Override
            public int getItemViewType(int position) {
                return getItemId(position);
            }

            @Override
            public boolean hasStableId() {
                return true;
            }

            @Override
            public CharSequence getItemTitle(int position) {
                return (position >= 0 && position < visibleTabLabels.size())
                        ? visibleTabLabels.get(position)
                        : "";
            }

            @Override
            public View createView(int viewType) {
                UniversalRecyclerView lv = tabListViews.get(viewType);
                if (lv != null) {
                    AndroidUtilities.removeFromParent(lv);
                    return lv;
                }
                UniversalRecyclerView fallback = tabListViews.get(TEST_FILTER_FULL);
                if (fallback != null) {
                    AndroidUtilities.removeFromParent(fallback);
                    return fallback;
                }
                return new FrameLayout(context);
            }

            @Override
            public void bindView(View view, int position, int viewType) {
                if (view instanceof UniversalRecyclerView && ((UniversalRecyclerView) view).adapter != null) {
                    ((UniversalRecyclerView) view).adapter.update(false);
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

        EveAdminUiChrome.applyFloatingTabbedBackdrop(
                setupChrome.actionBarFadeView, tabsContainer,
                Theme.key_windowBackgroundWhite, rp, lastActionBarBottomPx, tabsInitiallyVisible);

        errorEmptyView = new StickerEmptyView(context, null, StickerEmptyView.STICKER_TYPE_NO_CONTACTS, rp);
        errorEmptyView.setVisibility(View.GONE);
        errorEmptyView.setPadding(0, initialTopPadding, 0, lastNavBarInsetPx);

        int fadeInsertIdx = setupChrome.rootView.indexOfChild(setupChrome.actionBarFadeView);
        if (fadeInsertIdx < 0) {
            fadeInsertIdx = simpleActionBar != null
                    ? setupChrome.rootView.indexOfChild(simpleActionBar)
                    : setupChrome.rootView.getChildCount();
        }
        if (fadeInsertIdx < 0) {
            fadeInsertIdx = setupChrome.rootView.getChildCount();
        }

        int pagerTopMargin = EveAdminUiChrome.computeTabbedPagerTopMarginPx(lastActionBarBottomPx, tabsInitiallyVisible);
        FrameLayout.LayoutParams pagerLp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL);
        pagerLp.topMargin = pagerTopMargin;
        setupChrome.rootView.addView(viewPager, fadeInsertIdx, pagerLp);

        FrameLayout.LayoutParams emptyLp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL);
        emptyLp.topMargin = pagerTopMargin;
        setupChrome.rootView.addView(errorEmptyView, fadeInsertIdx + 1, emptyLp);

        int tabsInsertIdx = setupChrome.rootView.indexOfChild(setupChrome.actionBarFadeView) + 1;
        if (tabsInsertIdx <= 0 || tabsInsertIdx > setupChrome.rootView.getChildCount()) {
            tabsInsertIdx = setupChrome.rootView.getChildCount();
        }
        FrameLayout.LayoutParams tabsLp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, EveAdminUiChrome.TABS_BAR_HEIGHT_DP, Gravity.TOP);
        tabsLp.topMargin = lastActionBarBottomPx;
        setupChrome.rootView.addView(tabsContainer, tabsInsertIdx, tabsLp);

        tabsContainer.setVisibility(tabsInitiallyVisible ? View.VISIBLE : View.GONE);
        setupChrome.setExtraTopInsetPx(0);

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
        boolean tabsVisible = !visibleTabFilters.isEmpty();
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
        if (errorEmptyView != null && errorEmptyView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams emptyLp = (FrameLayout.LayoutParams) errorEmptyView.getLayoutParams();
            if (emptyLp.topMargin != pagerTopMargin) {
                emptyLp.topMargin = pagerTopMargin;
                if (!errorEmptyView.isInLayout()) {
                    errorEmptyView.setLayoutParams(emptyLp);
                } else {
                    errorEmptyView.requestLayout();
                }
            }
        }
        EveAdminUiChrome.applyFloatingTabbedBackdrop(
                chrome != null ? chrome.actionBarFadeView : null, tabsContainer,
                Theme.key_windowBackgroundWhite, getResourceProvider(), lastActionBarBottomPx, tabsVisible);
        int topPadding = EveAdminUiChrome.computeTabbedListTopPaddingPx(lastActionBarBottomPx, tabsVisible);
        for (UniversalRecyclerView lv : tabListViews.values()) {
            EveAdminUiChrome.applyTabbedPageListInsets(lv, topPadding, lastNavBarInsetPx);
        }
        if (errorEmptyView != null) {
            errorEmptyView.setPadding(0, topPadding, 0, lastNavBarInsetPx);
        }
    }

    private void onSwipeTabChanged(int position) {
        if (position < 0 || position >= visibleTabFilters.size()) {
            return;
        }
        int nextFilter = visibleTabFilters.get(position);
        if (testKindFilter != nextFilter) {
            userPickedTab = true;
            testKindFilter = nextFilter;
            syncHeaderSubtitleAndMirrorLists();
            UniversalRecyclerView activeList = tabListViews.get(nextFilter);
            if (activeList != null && activeList.adapter != null) {
                activeList.adapter.update(false);
            }
        }
    }

    private void applyCleanTheme() {
        if (chatRoot == null && listView == null) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        if (chatRoot != null) {
            chatRoot.setBackgroundColor(bgColor);
        }
        if (listView != null) {
            listView.setBackgroundColor(bgColor);
        }
        EveAdminUiChrome.applyFloatingTabbedBackdrop(
                chrome != null ? chrome.actionBarFadeView : null, tabsContainer,
                Theme.key_windowBackgroundWhite, rp, lastActionBarBottomPx, !visibleTabFilters.isEmpty());
        if (tabsView != null) {
            EveAdminUiChrome.configureTransparentTabSelector(tabsView);
            tabsView.updateColors();
        }
        for (UniversalRecyclerView lv : tabListViews.values()) {
            if (lv != null) {
                lv.setBackgroundColor(bgColor);
                lv.invalidate();
            }
        }
        if (avatarHeader != null) {
            avatarHeader.updateColors();
        }
        if (chrome != null) {
            chrome.syncHeaderBackdropAppearance();
        }
        updateList();
    }

    @Override
    public void onResume() {
        super.onResume();
        applyCleanTheme();
        autoSync.onResume();
        EveExamRepository.getInstance().flushPendingSubmits(null);
        if (examBannerCarousel != null) {
            refreshExamBanners(false);
            examBannerCarousel.onResumeCarousel();
        }
    }

    @Override
    public void onPause() {
        if (examBannerCarousel != null) {
            examBannerCarousel.onPauseCarousel();
        }
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        cancelLoadTestsTimeout();
        initialRefreshGate.cancel();
        autoSync.destroy();
        if (examBannerCarousel != null) {
            examBannerCarousel.releaseCarousel();
        }
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void cancelLoadTestsTimeout() {
        if (loadTestsTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(loadTestsTimeoutRunnable);
            loadTestsTimeoutRunnable = null;
        }
    }

    private void refreshExamBanners(boolean forceRefresh) {
        if (destroyed || exam == null) return;
        EveExamRepository repo = EveExamRepository.getInstance();
        examBanners = repo.getCachedBannersForPlacement(org.telegram.ui.eve.admin.EveAdminModels.BannerItem.PLACEMENT_EXAM, exam.id);
        if (examBannerCarousel != null) {
            examBannerCarousel.setBanners(examBanners);
        }
        repo.loadActiveBanners(forceRefresh, (ignored, err) -> {
            if (destroyed || exam == null) return;
            java.util.List<org.telegram.ui.eve.admin.EveAdminModels.BannerItem> latest =
                    repo.getCachedBannersForPlacement(org.telegram.ui.eve.admin.EveAdminModels.BannerItem.PLACEMENT_EXAM, exam.id);
            examBanners = latest;
            if (examBannerCarousel != null) {
                examBannerCarousel.setBanners(latest);
            }
            updateList();
        });
    }

    private void loadAll() {
        EveExamRepository repo = EveExamRepository.getInstance();
        hydrateAttemptHistory(repo.getCachedAttemptHistory());
        hydrateAttemptSessions(repo.getCachedAttemptSessions());
        if (exam != null && !TextUtils.isEmpty(exam.id) && leaderboardBundle == null) {
            leaderboardBundle = repo.getCachedLeaderboard(exam.id);
        }
        repo.loadAttemptHistory((list, err) -> {
            if (destroyed || list == null) return;
            hydrateAttemptHistory(list);
            applyFilter(searchQuery);
        });
        repo.loadAttemptSessions((sessions, err) -> {
            if (destroyed || sessions == null) return;
            hydrateAttemptSessions(sessions);
            applyFilter(searchQuery);
        });
        loadLeaderboardPreview();
        loadTests();
    }

    private void loadLeaderboardPreview() {
        if (exam == null || TextUtils.isEmpty(exam.id)) {
            return;
        }
        EveExamRepository.getInstance().loadLeaderboard(exam.id, (loaded, err) -> {
            if (destroyed || loaded == null) return;
            if (!leaderboardBundleEquals(leaderboardBundle, loaded)) {
                leaderboardBundle = loaded;
                updateList();
            }
        });
    }

    private static boolean leaderboardBundleEquals(
            @Nullable EveExamModels.LeaderboardBundle a,
            @Nullable EveExamModels.LeaderboardBundle b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.entries.size() != b.entries.size()) return false;
        int checkCount = Math.min(3, a.entries.size());
        for (int i = 0; i < checkCount; i++) {
            EveExamModels.LeaderboardEntry ea = a.entries.get(i);
            EveExamModels.LeaderboardEntry eb = b.entries.get(i);
            if (!TextUtils.equals(ea.userId, eb.userId)
                    || !TextUtils.equals(ea.displayName, eb.displayName)
                    || Double.compare(ea.score, eb.score) != 0) {
                return false;
            }
        }
        if (a.stats == null && b.stats == null) return true;
        if (a.stats == null || b.stats == null) return false;
        return a.stats.participants == b.stats.participants
                && Objects.equals(a.stats.myRank, b.stats.myRank)
                && Objects.equals(a.stats.myScore, b.stats.myScore);
    }

    private void hydrateAttemptHistory(@Nullable List<EveExamModels.AttemptResult> history) {
        if (history == null) return;
        latestAttemptsByKey.clear();
        for (EveExamModels.AttemptResult item : history) {
            if (item == null || TextUtils.isEmpty(item.examId)) continue;
            EveExamModels.AttemptResult prev = latestAttemptsByKey.get(item.examId);
            if (prev == null || item.timestampMs >= prev.timestampMs) {
                latestAttemptsByKey.put(item.examId, item);
            }
        }
    }

    private void hydrateAttemptSessions(@Nullable Map<String, EveExamModels.AttemptSessionSummary> sessions) {
        activeSessionsByKey.clear();
        if (sessions != null) {
            activeSessionsByKey.putAll(sessions);
        }
    }

    @NonNull
    public static String formatHeaderTestCountSubtitle(int testCount) {
        int safe = Math.max(0, testCount);
        return safe + (safe == 1 ? " test" : " tests");
    }

    private String buildHeaderMetadataSubtitle() {
        if (exam == null) {
            return "Mock Tests";
        }
        int testCount = liveTests.isEmpty() ? exam.liveTestCount : liveTests.size();
        return formatHeaderTestCountSubtitle(testCount);
    }

    private void loadTests() {
        if (exam == null) {
            loading = false;
            updateList();
            return;
        }
        final boolean adminMode = isExamAdmin();
        if (tests.isEmpty()) {
            List<EveExamModels.GeneratedTestSummary> cached = EveExamRepository.getInstance().getCachedTestsForExam(exam.id);
            if (cached != null && !cached.isEmpty()) {
                tests = cached;
                liveTests.clear();
                for (EveExamModels.GeneratedTestSummary t : tests) {
                    if (t != null && (adminMode || t.isLive())) {
                        liveTests.add(t);
                    }
                }
                Collections.sort(liveTests, NATURAL_TEST_COMPARATOR);
                applyFilter(searchQuery);
            }
        }
        loading = tests.isEmpty();
        errorMessage = "";
        if (loading) {
            updateList();
        }
        final int seq = ++loadTestsSeq;
        cancelLoadTestsTimeout();
        loadTestsTimeoutRunnable = () -> {
            loadTestsTimeoutRunnable = null;
            if (destroyed || seq != loadTestsSeq || !loading) {
                return;
            }
            loading = false;
            autoSync.markSynced();
            if (tests.isEmpty()) {
                errorMessage = "Request timed out while loading tests. Please tap Retry.";
            }
            applyFilter(searchQuery);
        };
        AndroidUtilities.runOnUIThread(loadTestsTimeoutRunnable, 25_000L);

        EveExamRepository.getInstance().loadTestsForExam(exam.id, (loaded, err) -> {
            if (destroyed || seq != loadTestsSeq) return;
            cancelLoadTestsTimeout();
            boolean hadNoTests = tests.isEmpty();
            loading = false;
            autoSync.markSynced();
            List<EveExamModels.GeneratedTestSummary> nextTests = loaded != null ? loaded : Collections.emptyList();
            String nextErr = err != null ? err.trim() : "";
            List<EveExamModels.GeneratedTestSummary> nextLive = new ArrayList<>();
            for (EveExamModels.GeneratedTestSummary t : nextTests) {
                if (t != null && (adminMode || t.isLive())) {
                    nextLive.add(t);
                }
            }
            Collections.sort(nextLive, NATURAL_TEST_COMPARATOR);
            boolean changed = hadNoTests || !nextErr.equals(errorMessage) || !testsListEquals(liveTests, nextLive);
            tests = nextTests;
            errorMessage = nextErr;
            liveTests.clear();
            liveTests.addAll(nextLive);
            if (changed) {
                applyFilter(searchQuery);
            } else {
                updateList();
            }
        });
    }

    private static boolean testsListEquals(
            List<EveExamModels.GeneratedTestSummary> a,
            List<EveExamModels.GeneratedTestSummary> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            EveExamModels.GeneratedTestSummary ta = a.get(i);
            EveExamModels.GeneratedTestSummary tb = b.get(i);
            if (!TextUtils.equals(ta.id, tb.id)
                    || !TextUtils.equals(ta.title, tb.title)
                    || !TextUtils.equals(ta.testNumber, tb.testNumber)
                    || !TextUtils.equals(ta.status, tb.status)
                    || ta.questionCount != tb.questionCount
                    || ta.availableFromMs != tb.availableFromMs
                    || !TextUtils.equals(ta.avatarUrl, tb.avatarUrl)
                    || !TextUtils.equals(ta.avatarEmoji, tb.avatarEmoji)
                    || ta.avatarColor != tb.avatarColor) {
                return false;
            }
        }
        return true;
    }

    private static final Pattern LABELED_NUMBER_PATTERN = Pattern.compile("(?:test|mock|set|paper|#)\\s*[-:#]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_NUMBER_PATTERN = Pattern.compile("(\\d+)\\s*$");
    private static final Pattern ANY_NUMBER_PATTERN = Pattern.compile("(\\d+)");

    public static final Comparator<EveExamModels.GeneratedTestSummary> NATURAL_TEST_COMPARATOR =
            EveExamTestsFragment::compareTestsAscending;

    public static int extractTestNumber(EveExamModels.GeneratedTestSummary test) {
        if (test == null) {
            return Integer.MAX_VALUE;
        }
        String label = test.testNumber != null ? test.testNumber.trim() : "";
        if (!label.isEmpty()) {
            Matcher m = LABELED_NUMBER_PATTERN.matcher(label);
            if (m.find()) {
                return safeParsePositiveInt(m.group(1));
            }
            Matcher mAny = ANY_NUMBER_PATTERN.matcher(label);
            if (mAny.find()) {
                return safeParsePositiveInt(mAny.group(1));
            }
        }
        String title = test.getDisplayTitle() != null ? test.getDisplayTitle().trim() : "";
        if (!title.isEmpty()) {
            Matcher m = LABELED_NUMBER_PATTERN.matcher(title);
            if (m.find()) {
                return safeParsePositiveInt(m.group(1));
            }
            Matcher mTrail = TRAILING_NUMBER_PATTERN.matcher(title);
            if (mTrail.find()) {
                return safeParsePositiveInt(mTrail.group(1));
            }
        }
        return Integer.MAX_VALUE;
    }

    private static int safeParsePositiveInt(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    public static int compareTestsAscending(
            EveExamModels.GeneratedTestSummary a,
            EveExamModels.GeneratedTestSummary b) {
        if (a == b) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        int numA = extractTestNumber(a);
        int numB = extractTestNumber(b);
        if (numA != numB) {
            return Integer.compare(numA, numB);
        }
        if (a.generatedAtMs != b.generatedAtMs) {
            if (a.generatedAtMs <= 0L) return 1;
            if (b.generatedAtMs <= 0L) return -1;
            return Long.compare(a.generatedAtMs, b.generatedAtMs);
        }
        int titleCmp = a.getDisplayTitle().compareToIgnoreCase(b.getDisplayTitle());
        if (titleCmp != 0) {
            return titleCmp;
        }
        return a.id.compareTo(b.id);
    }

    private void applyFilter(String query) {
        searchQuery = query != null ? query.trim() : "";
        boolean fullAllowed = exam == null || exam.enableFullTests;
        boolean topicAllowed = exam == null || exam.enableTopicTests;
        boolean pyqAllowed = exam == null || exam.enablePyqTests;

        int fullCount = 0;
        int topicCount = 0;
        int pyqCount = 0;
        for (EveExamModels.GeneratedTestSummary t : liveTests) {
            if (t == null) continue;
            if (t.isPyq()) {
                if (pyqAllowed) pyqCount++;
            } else if (t.isTopicWise()) {
                if (topicAllowed) topicCount++;
            } else {
                if (fullAllowed) fullCount++;
            }
        }

        List<Integer> nextFilters = new ArrayList<>(3);
        List<String> nextLabels = new ArrayList<>(3);
        if (fullAllowed) {
            nextFilters.add(TEST_FILTER_FULL);
            nextLabels.add("Full Mocks (" + fullCount + ")");
        }
        if (topicAllowed) {
            nextFilters.add(TEST_FILTER_TOPIC);
            nextLabels.add("Topic-Wise (" + topicCount + ")");
        }
        if (pyqAllowed) {
            nextFilters.add(TEST_FILTER_PYQ);
            nextLabels.add("PYQ (" + pyqCount + ")");
        }

        boolean filtersChanged = !nextFilters.equals(visibleTabFilters);
        boolean labelsChanged = !nextLabels.equals(visibleTabLabels);
        visibleTabFilters.clear();
        visibleTabFilters.addAll(nextFilters);
        visibleTabLabels.clear();
        visibleTabLabels.addAll(nextLabels);

        if (visibleTabFilters.isEmpty()) {
            testKindFilter = TEST_FILTER_ALL;
        } else if (!visibleTabFilters.contains(testKindFilter) || !userPickedTab) {
            if (fullAllowed && (fullCount > 0 || (!topicAllowed && !pyqAllowed) || (topicCount == 0 && pyqCount == 0))) {
                testKindFilter = TEST_FILTER_FULL;
            } else if (topicAllowed && (topicCount > 0 || !pyqAllowed)) {
                testKindFilter = TEST_FILTER_TOPIC;
            } else if (pyqAllowed) {
                testKindFilter = TEST_FILTER_PYQ;
            } else {
                testKindFilter = visibleTabFilters.get(0);
            }
        }

        if (tabsContainer != null) {
            tabsContainer.setVisibility(visibleTabFilters.isEmpty() ? View.GONE : View.VISIBLE);
            applyTabsAndPagerTopMargins();
        }
        if (viewPager != null) {
            if (filtersChanged || labelsChanged) {
                viewPager.fillTabs(false);
            }
            int selectedTab = Math.max(0, visibleTabFilters.indexOf(testKindFilter));
            if (selectedTab < visibleTabFilters.size() && viewPager.getCurrentPosition() != selectedTab) {
                viewPager.setPosition(selectedTab);
            }
        }

        filteredByKind.clear();
        groupedTopicsByKind.clear();
        String examIdForGroup = exam != null ? exam.id : "";
        for (int kind : visibleTabFilters) {
            List<EveExamModels.GeneratedTestSummary> kindFiltered = filterTestsByKindAndQuery(liveTests, kind, searchQuery);
            filteredByKind.put(kind, kindFiltered);
            if (kind == TEST_FILTER_TOPIC) {
                groupedTopicsByKind.put(kind, groupTopicTests(kindFiltered, latestAttemptsByKey, examIdForGroup));
            }
        }
        syncHeaderSubtitleAndMirrorLists();
        updateList();
    }

    private void syncHeaderSubtitleAndMirrorLists() {
        List<EveExamModels.GeneratedTestSummary> activeList = filteredByKind.get(testKindFilter);
        filteredTests.clear();
        if (activeList != null) {
            filteredTests.addAll(activeList);
        }
        groupedTopicRows.clear();
        if (testKindFilter == TEST_FILTER_TOPIC) {
            List<TopicTestGroup> groups = groupedTopicsByKind.get(TEST_FILTER_TOPIC);
            if (groups != null) {
                groupedTopicRows.addAll(groups);
            }
        }
        if (avatarHeader != null && exam != null) {
            String sub;
            if (!searchQuery.isEmpty()) {
                sub = filteredTests.size() + " matching";
            } else if (!liveTests.isEmpty()) {
                sub = formatHeaderTestCountSubtitle(filteredTests.size());
            } else {
                sub = buildHeaderMetadataSubtitle();
            }
            avatarHeader.update(
                    exam.id,
                    !TextUtils.isEmpty(exam.examName) ? exam.examName : "Exam",
                    sub,
                    exam.avatarUrl,
                    exam.avatarEmoji,
                    exam.avatarColor);
        }
    }

    private void updateList() {
        boolean showFullError = !loading && !errorMessage.isEmpty() && tests.isEmpty();
        if (errorEmptyView != null) {
            if (showFullError) {
                errorEmptyView.title.setText("Couldn't Load Tests");
                errorEmptyView.subtitle.setText(errorMessage);
                errorEmptyView.button.setText("Retry", false);
                errorEmptyView.button.setVisibility(View.VISIBLE);
                errorEmptyView.button.setOnClickListener(v -> loadTests());
                errorEmptyView.showProgress(false, false);
                errorEmptyView.setVisibility(View.VISIBLE);
            } else {
                errorEmptyView.setVisibility(View.GONE);
            }
        }
        if (viewPager != null) {
            viewPager.setVisibility(showFullError ? View.GONE : View.VISIBLE);
        }
        boolean animate = EveAdminUiChrome.shouldAnimateListUpdates(this);
        for (Map.Entry<Integer, UniversalRecyclerView> entry : tabListViews.entrySet()) {
            UniversalRecyclerView lv = entry.getValue();
            if (lv != null && lv.adapter != null) {
                lv.adapter.update(animate && entry.getKey() == testKindFilter);
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillPageItems(testKindFilter, items, adapter);
    }

    private void fillPageItems(int pageKind, ArrayList<UItem> items, UniversalAdapter adapter) {
        if (exam == null) {
            return;
        }
        items.add(UItem.asSpace(dp(2)));
        boolean isPrimaryTab = !visibleTabFilters.isEmpty() && pageKind == visibleTabFilters.get(0);
        if (isPrimaryTab && examBannerCarousel != null && !examBanners.isEmpty() && !EveExamRepository.getInstance().areBannersDisabled()) {
            UniversalRecyclerView pageRv = tabListViews.get(pageKind);
            if (examBannerCarousel.getParent() == null || examBannerCarousel.getParent() == pageRv) {
                items.add(UItem.asCustom(ID_EXAM_BANNER_SLOT, examBannerCarousel));
            }
        }

        if (loading && tests.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!errorMessage.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Tests",
                    errorMessage,
                    "Retry"));
            return;
        }

        if (visibleTabFilters.isEmpty()) {
            items.add(UItem.asShadow("All test modules are currently disabled for this exam."));
            return;
        }

        if (isPrimaryTab && searchQuery.isEmpty() && leaderboardBundle != null && exam.enableLeaderboard) {
            LeaderboardPreviewMeta previewMeta = buildLeaderboardPreviewMeta(leaderboardBundle, currentUid);
            items.add(LeaderboardPreviewFactory.of(ID_LEADERBOARD_PREVIEW, previewMeta));
        }

        if (pageKind == TEST_FILTER_TOPIC) {
            List<TopicTestGroup> pageGroups = groupedTopicsByKind.get(TEST_FILTER_TOPIC);
            if (pageGroups == null || pageGroups.isEmpty()) {
                items.add(UItem.asShadow(
                        searchQuery.isEmpty()
                                ? "No topic-wise tests available yet."
                                : "No matching topic-wise tests found."));
                return;
            }
            for (int i = 0; i < pageGroups.size(); i++) {
                TopicTestGroup group = pageGroups.get(i);
                EveExamModels.GeneratedTestSummary first = group.parts.get(0);
                String rowSubtitle = buildTopicGroupSubtitle(group, exam, latestAttemptsByKey, activeSessionsByKey);
                String badge;
                int badgeStyle;
                if (group.isMultiPart()) {
                    boolean anyInProgress = false;
                    for (EveExamModels.GeneratedTestSummary p : group.parts) {
                        String pKey = EveExamModels.buildAttemptKey(exam.id, p.id);
                        if (activeSessionsByKey.containsKey(pKey)) {
                            anyInProgress = true;
                            break;
                        }
                    }
                    if (anyInProgress) {
                        badge = "Resume";
                        badgeStyle = EveExamChatRowCell.BADGE_ORANGE;
                    } else {
                        badge = group.parts.size() + " Parts";
                        badgeStyle = group.doneCount >= group.parts.size()
                                ? EveExamChatRowCell.BADGE_GREEN
                                : EveExamChatRowCell.BADGE_BLUE;
                    }
                } else {
                    String singleKey = EveExamModels.buildAttemptKey(exam.id, first.id);
                    EveExamModels.AttemptSessionSummary activeSession = activeSessionsByKey.get(singleKey);
                    EveExamModels.AttemptResult attempt = latestAttemptsByKey.get(singleKey);
                    if (activeSession != null) {
                        badge = "Resume";
                        badgeStyle = EveExamChatRowCell.BADGE_ORANGE;
                    } else if (attempt != null) {
                        badge = "Restart";
                        badgeStyle = EveExamChatRowCell.BADGE_GREEN;
                    } else {
                        badge = "Start Test";
                        badgeStyle = EveExamChatRowCell.BADGE_BLUE;
                    }
                }
                String rowAvatarUrl = !TextUtils.isEmpty(first.avatarUrl) ? first.avatarUrl : exam.avatarUrl;
                String rowAvatarEmoji = !TextUtils.isEmpty(first.avatarEmoji) ? first.avatarEmoji : exam.avatarEmoji;
                int rowAvatarColor = first.avatarColor >= 0 ? first.avatarColor : exam.avatarColor;
                items.add(EveExamChatRowCell.Factory.of(
                        BASE_TEST_ID + i,
                        group,
                        new EveExamChatRowCell.Payload(
                                group.topicKey,
                                group.topicTitle,
                                rowSubtitle,
                                rowAvatarUrl,
                                rowAvatarEmoji,
                                rowAvatarColor,
                                badge,
                                badgeStyle)));
            }
            return;
        }

        List<EveExamModels.GeneratedTestSummary> pageTests = filteredByKind.get(pageKind);
        if (pageTests == null || pageTests.isEmpty()) {
            String emptyText;
            if (!searchQuery.isEmpty()) {
                emptyText = "No matching " + getTestKindFilterLabel(pageKind).toLowerCase(Locale.US) + " tests found.";
            } else if (pageKind == TEST_FILTER_PYQ) {
                emptyText = "No PYQ papers available yet.";
            } else {
                emptyText = "No full mock tests available yet.";
            }
            items.add(UItem.asShadow(emptyText));
            return;
        }

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < pageTests.size(); i++) {
            EveExamModels.GeneratedTestSummary test = pageTests.get(i);
            String attemptKey = EveExamModels.buildAttemptKey(exam.id, test.id);
            EveExamModels.AttemptResult attempt = latestAttemptsByKey.get(attemptKey);
            EveExamModels.AttemptSessionSummary activeSession = activeSessionsByKey.get(attemptKey);
            SmartTestRowMeta meta = buildSmartTestRowMeta(test, exam, attempt, activeSession, nowMs);
            String rowSubtitle = meta.subtitle;
            if (test.isTopicWise()) {
                String topicLabel = !test.topicTitle.isEmpty() ? ("Topic: " + test.topicTitle) : "Topic-Wise";
                rowSubtitle = rowSubtitle.isEmpty() ? topicLabel : (topicLabel + " \u2022 " + rowSubtitle);
            }
            if (EveExamRepository.getInstance().hasOfflineTest(attemptKey)) {
                rowSubtitle = rowSubtitle.isEmpty() ? "Downloaded" : (rowSubtitle + " \u2022 Downloaded");
            }
            String rowAvatarUrl = !TextUtils.isEmpty(test.avatarUrl) ? test.avatarUrl : exam.avatarUrl;
            String rowAvatarEmoji = !TextUtils.isEmpty(test.avatarEmoji) ? test.avatarEmoji : exam.avatarEmoji;
            int rowAvatarColor = test.avatarColor >= 0 ? test.avatarColor : exam.avatarColor;
            items.add(EveExamChatRowCell.Factory.of(
                    BASE_TEST_ID + i,
                    test,
                    new EveExamChatRowCell.Payload(
                            test.id,
                            test.getDisplayTitle(),
                            rowSubtitle,
                            rowAvatarUrl,
                            rowAvatarEmoji,
                            rowAvatarColor,
                            meta.badge,
                            meta.badgeStyle)));
        }
    }

    private void openExamLeaderboard() {
        if (exam != null && !exam.enableLeaderboard) {
            BulletinFactory.of(this).createErrorBulletin("Leaderboard is disabled for this exam.").show();
            return;
        }
        String target = exam != null && !exam.id.isEmpty() ? exam.id : "overall";
        String lbTitle = exam != null && !exam.examName.isEmpty() ? exam.examName : LocaleController.getString(R.string.EveLeaderboard);
        EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment(target, lbTitle));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        onClickForKind(testKindFilter, item, view, position, x, y);
    }

    private void onClickForKind(int pageKind, UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            loadTests();
            return;
        }
        if (item.id == ID_LEADERBOARD_PREVIEW) {
            openExamLeaderboard();
            return;
        }
        int idx = item.id - BASE_TEST_ID;
        if (pageKind == TEST_FILTER_TOPIC) {
            List<TopicTestGroup> pageGroups = groupedTopicsByKind.get(TEST_FILTER_TOPIC);
            if (pageGroups != null && idx >= 0 && idx < pageGroups.size()) {
                TopicTestGroup group = pageGroups.get(idx);
                if (group.isMultiPart()) {
                    showTopicPartsBottomSheet(group);
                } else if (!group.parts.isEmpty()) {
                    openTestLaunchDialog(group.parts.get(0));
                }
            }
            return;
        }
        List<EveExamModels.GeneratedTestSummary> pageTests = filteredByKind.get(pageKind);
        if (pageTests != null && idx >= 0 && idx < pageTests.size()) {
            openTestLaunchDialog(pageTests.get(idx));
        }
    }

    private void showTopicPartsBottomSheet(@NonNull TopicTestGroup group) {
        Activity activity = getParentActivity();
        if (activity == null || group.parts.isEmpty()) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(0, dp(16), 0, dp(10));

        TextView titleTv = new TextView(activity);
        titleTv.setText(group.topicTitle);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        titleTv.setPadding(dp(20), 0, dp(20), dp(4));
        container.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subTv = new TextView(activity);
        subTv.setText(group.parts.size() + " Parts \u2022 " + group.doneCount + "/" + group.parts.size() + " Completed");
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        subTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        subTv.setPadding(dp(20), 0, dp(20), dp(10));
        container.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        BottomSheet sheet = new BottomSheet.Builder(activity, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(container)
                .create();

        for (int i = 0; i < group.parts.size(); i++) {
            final EveExamModels.GeneratedTestSummary part = group.parts.get(i);
            int partNo = i + 1;
            int qs = part.questionCount > 0 ? part.questionCount : (exam != null ? exam.questionCount : 20);
            int mins = part.timeLimitMinutes > 0 ? part.timeLimitMinutes : Math.max(10, Math.round(qs * 0.75f));
            String partLabel = "Part " + partNo + " (" + getTopicPartDifficultyLabel(partNo) + ")";
            String aKey = EveExamModels.buildAttemptKey(exam != null ? exam.id : part.examId, part.id);
            EveExamModels.AttemptSessionSummary activeSession = activeSessionsByKey.get(aKey);
            EveExamModels.AttemptResult attempt = latestAttemptsByKey.get(aKey);
            String valueText;
            if (activeSession != null) {
                valueText = "Resume";
            } else if (attempt != null) {
                valueText = "Restart \u2022 Completed";
            } else {
                valueText = qs + " Qs \u2022 " + mins + " min";
            }
            BottomSheet.BottomSheetCell cell = new BottomSheet.BottomSheetCell(activity, 0, rp);
            SpannableStringBuilder labelBuilder = new SpannableStringBuilder(partLabel);
            int valStart = labelBuilder.length();
            labelBuilder.append("  \u2022  ").append(valueText);
            labelBuilder.setSpan(
                    new ForegroundColorSpan(Theme.getColor(Theme.key_dialogTextGray3, rp)),
                    valStart,
                    labelBuilder.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            cell.setTextAndIcon(labelBuilder, R.drawable.ic_play);
            cell.setOnClickListener(v -> {
                sheet.dismiss();
                openTestLaunchDialog(part);
            });
            container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }

        showDialog(sheet);
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return onLongClickForKind(testKindFilter, item, view, position, x, y);
    }

    private boolean onLongClickForKind(int pageKind, UItem item, View view, int position, float x, float y) {
        if (item == null || item.id < BASE_TEST_ID) {
            return false;
        }
        int idx = item.id - BASE_TEST_ID;
        EveExamModels.GeneratedTestSummary selected = null;
        if (pageKind == TEST_FILTER_TOPIC) {
            List<TopicTestGroup> pageGroups = groupedTopicsByKind.get(TEST_FILTER_TOPIC);
            if (pageGroups != null && idx >= 0 && idx < pageGroups.size()) {
                TopicTestGroup g = pageGroups.get(idx);
                if (!g.parts.isEmpty()) selected = g.parts.get(0);
            }
        } else {
            List<EveExamModels.GeneratedTestSummary> pageTests = filteredByKind.get(pageKind);
            if (pageTests != null && idx >= 0 && idx < pageTests.size()) {
                selected = pageTests.get(idx);
            }
        }
        if (selected == null) {
            return false;
        }
        final EveExamModels.GeneratedTestSummary target = selected;
        final String targetAttemptKey = exam != null ? EveExamModels.buildAttemptKey(exam.id, target.id) : target.id;
        final boolean isDownloaded = EveExamRepository.getInstance().hasOfflineTest(targetAttemptKey);
        ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
        options.add(
                isDownloaded ? R.drawable.msg_delete : R.drawable.msg_download,
                isDownloaded ? "Remove Offline Copy" : "Download for Offline",
                () -> toggleOfflineDownload(target, targetAttemptKey));
        if (isExamAdmin()) {
            final boolean isLive = target.isLive();
            options.add(
                    isLive ? R.drawable.msg_archive : R.drawable.msg_folders,
                    isLive ? "Move to Draft" : "Publish Live",
                    () -> toggleTestStatus(target, isLive ? "paused" : "live"));
            options.add(
                    R.drawable.msg_delete,
                    "Delete Test",
                    true,
                    () -> confirmDeleteTest(target));
        }
        options.show();
        return true;
    }

    private void toggleOfflineDownload(@NonNull EveExamModels.GeneratedTestSummary target, @NonNull String attemptKey) {
        if (destroyed) return;
        EveExamRepository repo = EveExamRepository.getInstance();
        if (repo.hasOfflineTest(attemptKey)) {
            repo.removeOfflineTest(attemptKey);
            updateList();
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Offline copy removed").show();
            return;
        }
        String srcExamId = exam != null ? exam.id : target.examId;
        int fallbackMin = target.timeLimitMinutes > 0 ? target.timeLimitMinutes : (exam != null ? exam.timeLimitMinutes : 0);
        boolean fallbackOmr = exam != null && exam.omrFifthOptionEnabled;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Downloading test for offline...").show();
        repo.downloadTestForOffline(attemptKey, srcExamId, target.id, fallbackMin, fallbackOmr, (qCount, err) -> {
            if (destroyed) return;
            if (qCount == null || !TextUtils.isEmpty(err)) {
                BulletinFactory.of(EveExamTestsFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(err) ? err : "Offline download failed.").show();
                return;
            }
            updateList();
            BulletinFactory.of(EveExamTestsFragment.this)
                    .createSimpleBulletin(R.raw.contact_check, "Downloaded for offline (" + qCount + " Qs)").show();
        });
    }

    private void openExamAdminDetail() {
        EveAdminModels.AdminExamItem adminExam = EveAdminUiChrome.resolveAdminExamItem(exam);
        if (adminExam == null) return;
        EveAdminRepository.ExamsCatalogData catalog = EveAdminRepository.getInstance().getCachedExamsCatalog();
        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(
                adminExam,
                catalog != null ? catalog.generatedTests : null,
                this::loadAll));
    }

    private void assembleTestFromBankNow() {
        if (destroyed || exam == null) return;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Assembling test from Question Bank...").show();
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject root) {
                if (destroyed) return;
                BulletinFactory.of(EveExamTestsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Mock test assembled").show();
                loadAll();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveExamTestsFragment.this)
                        .createErrorBulletin(message != null ? message : "Assemble failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.assembleTestFromBank(token, exam.id, exam.questionCount, exam.testNumber)));
    }

    private void toggleTestStatus(EveExamModels.GeneratedTestSummary selected, String nextStatus) {
        if (destroyed || selected == null) return;
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                repo.invalidateCache();
                BulletinFactory.of(EveExamTestsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                loadAll();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveExamTestsFragment.this)
                        .createErrorBulletin(message != null ? message : "Update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateGeneratedTestStatus(token, selected.id, nextStatus);
            repo.postSuccess(cb, "live".equals(nextStatus) ? "Test published live." : "Test moved to draft.");
        });
    }

    private void confirmDeleteTest(EveExamModels.GeneratedTestSummary selected) {
        Activity activity = getParentActivity();
        if (activity == null || selected == null) return;
        String safeTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(selected.getDisplayTitle());
        String liveWarning = selected.isLive()
                ? "\u26A0 Warning: This mock test is currently LIVE for students.\n\n"
                : "";
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle(selected.isLive() ? "Delete Live Mock Test?" : "Delete Mock Test?")
                .setMessage(liveWarning + "Delete \"" + safeTitle + "\" along with its sessions and student attempts permanently? This action cannot be undone.")
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    EveAdminRepository repo = EveAdminRepository.getInstance();
                    EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            if (destroyed) return;
                            repo.invalidateCache();
                            BulletinFactory.of(EveExamTestsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, msg).show();
                            loadAll();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveExamTestsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Delete failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.deleteGeneratedTest(token, selected.id);
                        repo.postSuccess(cb, "Mock test deleted.");
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void showExamInfoDialog() {
        Activity activity = getParentActivity();
        if (activity == null || exam == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(LocaleController.getString(R.string.EveCategory)).append(": ").append(exam.category).append("\n");
        sb.append(LocaleController.getString(R.string.EveTimeLimit)).append(": ").append(exam.timeLimitMinutes).append(" min");
        if (exam.omrFifthOptionEnabled && exam.extraMinutesForE > 0) {
            sb.append(" (+").append(exam.extraMinutesForE).append("m Option E)");
        }
        sb.append("\n");
        sb.append(LocaleController.getString(R.string.EveQuestionsPerTest)).append(": ").append(exam.questionCount)
                .append(" (Total Marks: ").append(org.telegram.ui.eve.admin.EveAdminModels.MarkingRules.formatCompactNumber(exam.totalMarks)).append(")\n");
        sb.append(LocaleController.getString(R.string.EveNegativeMarking)).append(": ").append(exam.negativeMarkingText).append("\n");
        if (exam.omrFifthOptionEnabled) {
            sb.append("OMR 5th Option (Option E): Active (Blank penalty: ")
                    .append(exam.blankPenaltyText)
                    .append(", >").append(org.telegram.ui.eve.admin.EveAdminModels.MarkingRules.formatCompactNumber(exam.disqualifyBlankPct))
                    .append("% unmarked disqualifies)\n");
        }
        if ("premium".equalsIgnoreCase(exam.accessRule)) {
            sb.append("Access: EVE Premium Required\n");
        } else if ("first_n_free".equalsIgnoreCase(exam.accessRule)) {
            sb.append("Access: First ").append(Math.max(1, exam.freeMockLimit)).append(" Mock Test(s) Free\n");
        } else {
            sb.append("Access: Free for All\n");
        }
        if (!TextUtils.isEmpty(exam.targetExamDate)) {
            sb.append("Target Exam Date: ").append(exam.targetExamDate).append("\n");
        }
        sb.append("Live Mock Tests: ").append(Math.max(liveTests.size(), exam.liveTestCount));
        if (!TextUtils.isEmpty(exam.nextTestLabel)) {
            sb.append("\nLatest Test: ").append(exam.nextTestLabel);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(EveAnimatedEmojiHelper.decode(exam.examName, null));
        builder.setMessage(sb.toString());
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        showDialog(builder.create());
    }

    @NonNull
    public static List<String> getLaunchDialogActionOrder() {
        return getLaunchDialogActionOrder(false, false);
    }

    @NonNull
    public static List<String> getLaunchDialogActionOrder(boolean hasAttempt) {
        return getLaunchDialogActionOrder(hasAttempt, false);
    }

    @NonNull
    public static List<String> getLaunchDialogActionOrder(boolean hasAttempt, boolean hasActiveSession) {
        String primary = hasActiveSession ? "Resume" : (hasAttempt ? "Restart" : "Start Test");
        return java.util.Arrays.asList(primary, "Leaderboard", "Cancel");
    }

    @NonNull
    public static String buildLaunchDialogMetadata(
            @Nullable EveExamModels.ExamSummary exam,
            @NonNull EveExamModels.GeneratedTestSummary selected) {
        int qCount = selected.questionCount > 0 ? selected.questionCount : (exam != null ? exam.questionCount : 20);
        int mins = selected.timeLimitMinutes > 0
                ? selected.timeLimitMinutes
                : (selected.isTopicWise()
                        ? Math.max(10, Math.round(qCount * 0.75f))
                        : (exam != null && exam.timeLimitMinutes > 0 ? exam.timeLimitMinutes : 30));
        String rawNeg = exam != null && exam.negativeMarkingText != null && !exam.negativeMarkingText.trim().isEmpty()
                ? exam.negativeMarkingText.trim()
                : "0";
        String negMeta;
        if ("0".equals(rawNeg) || "0.0".equals(rawNeg) || "none".equalsIgnoreCase(rawNeg)) {
            negMeta = "No Negative";
        } else {
            String formattedNeg = rawNeg.startsWith("-") ? rawNeg : ("-" + rawNeg);
            negMeta = formattedNeg + " Negative";
        }
        return qCount + " Questions \u2022 " + mins + " Min \u2022 " + negMeta;
    }

    private void openTestLaunchDialog(EveExamModels.GeneratedTestSummary selected) {
        Activity activity = getParentActivity();
        if (activity == null || selected == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final EveExamRepository repo = EveExamRepository.getInstance();
        String attemptKey = EveExamModels.buildAttemptKey(exam != null ? exam.id : selected.examId, selected.id);
        String metadata = buildLaunchDialogMetadata(exam, selected);
        EveExamModels.AttemptResult pastAttempt = latestAttemptsByKey.get(attemptKey);
        EveExamModels.AttemptSessionSummary activeSession = activeSessionsByKey.get(attemptKey);
        if (activeSession == null) {
            activeSession = repo.getActiveSessionForKey(attemptKey);
        }
        final boolean hasActiveSession = activeSession != null;

        SpannableStringBuilder messageBuilder = new SpannableStringBuilder(metadata);
        if (hasActiveSession) {
            String statusText = "\nIn progress \u2022 Tap Resume to continue";
            int start = messageBuilder.length();
            messageBuilder.append(statusText);
            int end = messageBuilder.length();
            messageBuilder.setSpan(new ForegroundColorSpan(Theme.getColor(Theme.key_color_orange, rp)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            messageBuilder.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else if (pastAttempt != null) {
            String statusText = "\nCompleted \u2022 Tap Restart for a fresh attempt";
            int start = messageBuilder.length();
            messageBuilder.append(statusText);
            int end = messageBuilder.length();
            messageBuilder.setSpan(new ForegroundColorSpan(Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            messageBuilder.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        LinearLayout sheetContainer = new LinearLayout(activity);
        sheetContainer.setOrientation(LinearLayout.VERTICAL);
        sheetContainer.setPadding(0, dp(18), 0, dp(8));

        TextView titleView = EveAnimatedEmojiHelper.createEmojiTextView(activity);
        EveAnimatedEmojiHelper.bindText(titleView, selected.getDisplayTitle());
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        titleView.setPadding(dp(20), 0, dp(20), dp(6));
        sheetContainer.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView metaView = new TextView(activity);
        metaView.setText(messageBuilder);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        metaView.setLineSpacing(dp(3), 1f);
        metaView.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        metaView.setPadding(dp(20), 0, dp(20), dp(10));
        sheetContainer.addView(metaView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final String[] pickedLang = new String[] {
                repo.resolveInitialLanguageForExam(exam, attemptKey)
        };
        if (exam == null || !exam.isHindiOnly()) {
            LinearLayout langRow = new LinearLayout(activity);
            langRow.setOrientation(LinearLayout.HORIZONTAL);
            langRow.setGravity(Gravity.CENTER_VERTICAL);
            langRow.setPadding(dp(20), dp(4), dp(20), dp(12));

            TextView langTitle = new TextView(activity);
            langTitle.setText(exam != null && exam.isBilingual() ? "Language (Bilingual)" : "Test Language");
            langTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            langTitle.setTypeface(AndroidUtilities.bold());
            langTitle.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            langRow.addView(langTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView enChip = new TextView(activity);
            TextView hiChip = new TextView(activity);
            enChip.setText("English");
            hiChip.setText("Hindi");
            enChip.setGravity(Gravity.CENTER);
            hiChip.setGravity(Gravity.CENTER);
            enChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            hiChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            enChip.setTypeface(AndroidUtilities.bold());
            hiChip.setTypeface(AndroidUtilities.bold());
            enChip.setPadding(dp(12), dp(6), dp(12), dp(6));
            hiChip.setPadding(dp(12), dp(6), dp(12), dp(6));

            Runnable syncLangChips = () -> {
                boolean isHi = "hindi".equals(pickedLang[0]);
                int activeBg = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
                int activeFg = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
                int idleBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
                int idleFg = Theme.getColor(Theme.key_dialogTextBlack, rp);
                enChip.setBackground(Theme.createRoundRectDrawable(dp(10), isHi ? idleBg : activeBg));
                enChip.setTextColor(isHi ? idleFg : activeFg);
                hiChip.setBackground(Theme.createRoundRectDrawable(dp(10), isHi ? activeBg : idleBg));
                hiChip.setTextColor(isHi ? activeFg : idleFg);
            };
            syncLangChips.run();

            enChip.setOnClickListener(v -> {
                pickedLang[0] = "english";
                repo.setAttemptLanguage(attemptKey, "english");
                repo.setPreferredTestLanguage("english");
                syncLangChips.run();
            });
            hiChip.setOnClickListener(v -> {
                pickedLang[0] = "hindi";
                repo.setAttemptLanguage(attemptKey, "hindi");
                repo.setPreferredTestLanguage("hindi");
                syncLangChips.run();
            });
            langRow.addView(enChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            langRow.addView(hiChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            sheetContainer.addView(langRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        final boolean allowTutorMode = selected.isTopicWise() || selected.isPyq();
        final boolean[] pickedTutor = new boolean[] { false };
        if (allowTutorMode) {
            LinearLayout modeRow = new LinearLayout(activity);
            modeRow.setOrientation(LinearLayout.HORIZONTAL);
            modeRow.setGravity(Gravity.CENTER_VERTICAL);
            modeRow.setPadding(dp(20), dp(4), dp(20), dp(12));

            TextView modeTitle = new TextView(activity);
            modeTitle.setText("Mode");
            modeTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            modeTitle.setTypeface(AndroidUtilities.bold());
            modeTitle.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            modeRow.addView(modeTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView timedChip = new TextView(activity);
            TextView tutorChip = new TextView(activity);
            timedChip.setText("Timed Test");
            tutorChip.setText("Tutor Mode");
            timedChip.setGravity(Gravity.CENTER);
            tutorChip.setGravity(Gravity.CENTER);
            timedChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tutorChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            timedChip.setTypeface(AndroidUtilities.bold());
            tutorChip.setTypeface(AndroidUtilities.bold());
            timedChip.setPadding(dp(12), dp(6), dp(12), dp(6));
            tutorChip.setPadding(dp(12), dp(6), dp(12), dp(6));

            Runnable syncModeChips = () -> {
                boolean t = pickedTutor[0];
                int activeBg = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
                int activeFg = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
                int idleBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
                int idleFg = Theme.getColor(Theme.key_dialogTextBlack, rp);
                timedChip.setBackground(Theme.createRoundRectDrawable(dp(10), t ? idleBg : activeBg));
                timedChip.setTextColor(t ? idleFg : activeFg);
                tutorChip.setBackground(Theme.createRoundRectDrawable(dp(10), t ? activeBg : idleBg));
                tutorChip.setTextColor(t ? activeFg : idleFg);
            };
            syncModeChips.run();
            timedChip.setOnClickListener(v -> {
                pickedTutor[0] = false;
                syncModeChips.run();
            });
            tutorChip.setOnClickListener(v -> {
                pickedTutor[0] = true;
                syncModeChips.run();
            });
            modeRow.addView(timedChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            modeRow.addView(tutorChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            sheetContainer.addView(modeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        View divider = new View(activity);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        sheetContainer.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 0, 0, 4));

        BottomSheet sheet = new BottomSheet.Builder(activity, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(sheetContainer)
                .create();

        int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int primaryColor = hasActiveSession
                ? Theme.getColor(Theme.key_color_orange, rp)
                : (pastAttempt != null ? Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp) : accentBlue);
        int redColor = Theme.getColor(Theme.key_text_RedRegular, rp);

        BottomSheet.BottomSheetCell startCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        String primaryLabel = hasActiveSession
                ? "Resume"
                : (pastAttempt != null ? "Restart" : LocaleController.getString(R.string.EveStartTest));
        startCell.setTextAndIcon(primaryLabel, R.drawable.ic_play);
        startCell.setTextColor(primaryColor);
        startCell.setIconColor(primaryColor);
        startCell.setOnClickListener(v -> {
            sheet.dismiss();
            if (!hasActiveSession) {
                repo.clearLocalDraft(attemptKey);
            }
            EveAdminUiChrome.safePresentFragment(this, new EveTestPlayerFragment(exam, selected, "hindi".equals(pickedLang[0]), allowTutorMode && pickedTutor[0]));
        });
        sheetContainer.addView(startCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        final boolean isDownloadedNow = repo.hasOfflineTest(attemptKey);
        BottomSheet.BottomSheetCell offlineCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        offlineCell.setTextAndIcon(
                isDownloadedNow ? "Remove Offline Copy" : "Download for Offline",
                isDownloadedNow ? R.drawable.msg_delete : R.drawable.msg_download);
        offlineCell.setOnClickListener(v -> {
            sheet.dismiss();
            toggleOfflineDownload(selected, attemptKey);
        });
        sheetContainer.addView(offlineCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        if (exam == null || exam.enableLeaderboard) {
            BottomSheet.BottomSheetCell leaderboardCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
            leaderboardCell.setTextAndIcon(LocaleController.getString(R.string.EveLeaderboard), R.drawable.msg_stats);
            leaderboardCell.setOnClickListener(v -> {
                sheet.dismiss();
                EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment(attemptKey, selected.getDisplayTitle()));
            });
            sheetContainer.addView(leaderboardCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }

        BottomSheet.BottomSheetCell cancelCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        cancelCell.setTextAndIcon(LocaleController.getString(R.string.Cancel), R.drawable.msg_close);
        cancelCell.setTextColor(redColor);
        cancelCell.setIconColor(redColor);
        cancelCell.setOnClickListener(v -> sheet.dismiss());
        sheetContainer.addView(cancelCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        showDialog(sheet);
    }

    public static final class LeaderboardPreviewSlot {
        public final int rank;
        public final String displayName;
        public final String scoreLabel;
        public final boolean isSelf;

        public LeaderboardPreviewSlot(int rank, String displayName, String scoreLabel, boolean isSelf) {
            this.rank = rank;
            this.displayName = displayName != null ? displayName : "Student";
            this.scoreLabel = scoreLabel != null ? scoreLabel : "";
            this.isSelf = isSelf;
        }

        @Override
        public boolean equals(@Nullable Object o) {
            if (this == o) return true;
            if (!(o instanceof LeaderboardPreviewSlot)) return false;
            LeaderboardPreviewSlot other = (LeaderboardPreviewSlot) o;
            return rank == other.rank
                    && isSelf == other.isSelf
                    && TextUtils.equals(displayName, other.displayName)
                    && TextUtils.equals(scoreLabel, other.scoreLabel);
        }

        @Override
        public int hashCode() {
            return Objects.hash(rank, displayName, scoreLabel, isSelf);
        }
    }

    public static final class LeaderboardPreviewMeta {
        public final int participants;
        public final List<LeaderboardPreviewSlot> topThree;
        @Nullable
        public final Integer myRank;
        public final String rankPillText;
        public final String footerText;

        public LeaderboardPreviewMeta(
                int participants,
                List<LeaderboardPreviewSlot> topThree,
                @Nullable Integer myRank,
                String rankPillText,
                String footerText) {
            this.participants = Math.max(0, participants);
            this.topThree = topThree != null ? Collections.unmodifiableList(new ArrayList<>(topThree)) : Collections.emptyList();
            this.myRank = myRank;
            this.rankPillText = rankPillText != null ? rankPillText : "View All";
            this.footerText = footerText != null ? footerText : "";
        }

        @Override
        public boolean equals(@Nullable Object o) {
            if (this == o) return true;
            if (!(o instanceof LeaderboardPreviewMeta)) return false;
            LeaderboardPreviewMeta other = (LeaderboardPreviewMeta) o;
            return participants == other.participants
                    && Objects.equals(myRank, other.myRank)
                    && Objects.equals(topThree, other.topThree)
                    && TextUtils.equals(rankPillText, other.rankPillText)
                    && TextUtils.equals(footerText, other.footerText);
        }

        @Override
        public int hashCode() {
            return Objects.hash(participants, topThree, myRank, rankPillText, footerText);
        }
    }

    @NonNull
    public static LeaderboardPreviewMeta buildLeaderboardPreviewMeta(
            @Nullable EveExamModels.LeaderboardBundle bundle,
            @Nullable String selfUid) {
        if (bundle == null) {
            return new LeaderboardPreviewMeta(0, Collections.emptyList(), null, "View All", "");
        }
        List<EveExamModels.LeaderboardEntry> entries = bundle.entries != null ? bundle.entries : Collections.emptyList();
        int participants = bundle.stats != null && bundle.stats.participants > 0
                ? bundle.stats.participants
                : entries.size();
        String cleanSelf = selfUid != null ? selfUid.trim() : "";

        Integer derivedRank = bundle.stats != null ? bundle.stats.myRank : null;
        Double derivedScore = bundle.stats != null ? bundle.stats.myScore : null;
        List<LeaderboardPreviewSlot> top = new ArrayList<>(3);
        for (int i = 0; i < entries.size(); i++) {
            EveExamModels.LeaderboardEntry e = entries.get(i);
            if (e == null) continue;
            boolean isSelf = !cleanSelf.isEmpty() && TextUtils.equals(cleanSelf, e.userId);
            if (isSelf && (derivedRank == null || derivedRank <= 0)) {
                derivedRank = i + 1;
                derivedScore = e.score;
            }
            if (top.size() < 3) {
                String scoreLabel = e.total > 0
                        ? (EveLeaderboardFragment.formatScore(e.score) + "/" + e.total)
                        : EveLeaderboardFragment.formatScore(e.score);
                top.add(new LeaderboardPreviewSlot(i + 1, e.displayName, scoreLabel, isSelf));
            }
        }
        String pill = (derivedRank != null && derivedRank > 0)
                ? ("Your Rank #" + derivedRank)
                : "View All \u203A";
        String footer = "";
        if (entries.isEmpty()) {
            footer = "No rankings yet \u2022 Tap to open leaderboard";
        } else if (derivedRank != null && derivedRank > 3) {
            StringBuilder sb = new StringBuilder();
            sb.append("You are #").append(derivedRank);
            if (participants > 0) {
                sb.append(" of ").append(participants);
            }
            if (derivedScore != null) {
                sb.append(" \u2022 ").append(EveLeaderboardFragment.formatScore(derivedScore)).append(" pts");
            }
            footer = sb.toString();
        }
        return new LeaderboardPreviewMeta(participants, top, derivedRank, pill, footer);
    }

    private static final class PreviewViews {
        final Theme.ResourcesProvider rp;
        final LinearLayout card;
        final TextView titleView;
        final TextView countView;
        final TextView rankPillView;
        final LinearLayout podiumRow;
        final LinearLayout[] slotBoxes = new LinearLayout[3];
        final TextView[] medalViews = new TextView[3];
        final TextView[] nameViews = new TextView[3];
        final TextView[] scoreViews = new TextView[3];
        final TextView footerView;

        PreviewViews(
                Theme.ResourcesProvider rp,
                LinearLayout card,
                TextView titleView,
                TextView countView,
                TextView rankPillView,
                LinearLayout podiumRow,
                TextView footerView) {
            this.rp = rp;
            this.card = card;
            this.titleView = titleView;
            this.countView = countView;
            this.rankPillView = rankPillView;
            this.podiumRow = podiumRow;
            this.footerView = footerView;
        }
    }

    private static final class LeaderboardPreviewFactory extends UItem.UItemFactory<LinearLayout> {
        static {
            setup(new LeaderboardPreviewFactory());
        }

        @Override
        public LinearLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            LinearLayout root = new LinearLayout(context);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(12), dp(6), dp(12), dp(6));

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.setDuplicateParentStateEnabled(true);

            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            headerRow.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            TextView countView = new TextView(context);
            countView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            countView.setSingleLine(true);
            countView.setEllipsize(TextUtils.TruncateAt.END);
            headerRow.addView(countView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 6, 0));

            TextView rankPillView = new TextView(context);
            rankPillView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            rankPillView.setTypeface(AndroidUtilities.bold());
            rankPillView.setSingleLine(true);
            rankPillView.setPadding(dp(8), dp(3), dp(8), dp(3));
            headerRow.addView(rankPillView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            card.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout podiumRow = new LinearLayout(context);
            podiumRow.setOrientation(LinearLayout.HORIZONTAL);
            podiumRow.setBaselineAligned(false);
            PreviewViews views = new PreviewViews(rp, card, titleView, countView, rankPillView, podiumRow, new TextView(context));

            for (int i = 0; i < 3; i++) {
                LinearLayout slot = new LinearLayout(context);
                slot.setOrientation(LinearLayout.VERTICAL);
                slot.setGravity(Gravity.CENTER_HORIZONTAL);
                slot.setPadding(dp(6), dp(6), dp(6), dp(6));

                TextView medalTv = new TextView(context);
                medalTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
                medalTv.setGravity(Gravity.CENTER);
                views.medalViews[i] = medalTv;
                slot.addView(medalTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

                TextView nameTv = new TextView(context);
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                nameTv.setTypeface(AndroidUtilities.bold());
                nameTv.setGravity(Gravity.CENTER);
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                views.nameViews[i] = nameTv;
                slot.addView(nameTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 1));

                TextView scoreTv = new TextView(context);
                scoreTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                scoreTv.setGravity(Gravity.CENTER);
                scoreTv.setSingleLine(true);
                views.scoreViews[i] = scoreTv;
                slot.addView(scoreTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

                views.slotBoxes[i] = slot;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f);
                if (i > 0) lp.leftMargin = dp(6);
                podiumRow.addView(slot, lp);
            }
            card.addView(podiumRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            views.footerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            views.footerView.setSingleLine(true);
            views.footerView.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(views.footerView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

            root.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            root.setTag(views);
            return root;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (!(view.getTag() instanceof PreviewViews) || !(item.object instanceof LeaderboardPreviewMeta)) {
                return;
            }
            PreviewViews views = (PreviewViews) view.getTag();
            LeaderboardPreviewMeta meta = (LeaderboardPreviewMeta) item.object;
            Theme.ResourcesProvider rp = views.rp;

            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
            int selector = Theme.getColor(Theme.key_listSelector, rp);

            views.card.setBackground(EveResultDetailFragment.createRoundedBorderSelectorDrawable(
                    dp(14), Theme.multAlpha(accent, 0.06f), Theme.multAlpha(accent, 0.18f), Math.max(1, dp(1)), selector));

            CharSequence trophyTitle = Emoji.replaceEmoji("\uD83C\uDFC6 Leaderboard", views.titleView.getPaint().getFontMetricsInt(), false);
            views.titleView.setText(trophyTitle != null ? trophyTitle : "Leaderboard");
            views.titleView.setTextColor(black);

            views.countView.setText(meta.participants > 0
                    ? ("\u2022 " + meta.participants + " ranked")
                    : "");
            views.countView.setTextColor(gray);

            views.rankPillView.setText(meta.rankPillText);
            views.rankPillView.setTextColor(blue);
            views.rankPillView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(blue, 0.12f)));

            if (meta.topThree.isEmpty()) {
                views.podiumRow.setVisibility(View.GONE);
            } else {
                views.podiumRow.setVisibility(View.VISIBLE);
                String[] medals = new String[] { "\uD83E\uDD47", "\uD83E\uDD48", "\uD83E\uDD49" };
                for (int i = 0; i < 3; i++) {
                    LinearLayout slotBox = views.slotBoxes[i];
                    if (i >= meta.topThree.size()) {
                        slotBox.setVisibility(View.INVISIBLE);
                        continue;
                    }
                    slotBox.setVisibility(View.VISIBLE);
                    LeaderboardPreviewSlot slot = meta.topThree.get(i);
                    CharSequence mSeq = Emoji.replaceEmoji(medals[i], views.medalViews[i].getPaint().getFontMetricsInt(), false);
                    views.medalViews[i].setText(mSeq != null ? mSeq : medals[i]);
                    views.nameViews[i].setText(slot.isSelf ? (slot.displayName + " (You)") : slot.displayName);
                    views.nameViews[i].setTextColor(slot.isSelf ? blue : black);
                    views.scoreViews[i].setText(slot.scoreLabel);
                    views.scoreViews[i].setTextColor(gray);
                    slotBox.setBackground(Theme.createRoundRectDrawable(
                            dp(10),
                            slot.isSelf ? Theme.multAlpha(blue, 0.12f) : Theme.multAlpha(gray, 0.08f)));
                }
            }

            if (TextUtils.isEmpty(meta.footerText)) {
                views.footerView.setVisibility(View.GONE);
            } else {
                views.footerView.setVisibility(View.VISIBLE);
                views.footerView.setText(meta.footerText);
                views.footerView.setTextColor(meta.myRank != null && meta.myRank > 3 ? blue : gray);
            }
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            return Objects.equals(a.object, b.object);
        }

        static UItem of(int id, @NonNull LeaderboardPreviewMeta meta) {
            UItem item = UItem.ofFactory(LeaderboardPreviewFactory.class);
            item.id = id;
            item.object = meta;
            return item;
        }
    }
}
