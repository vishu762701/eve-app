package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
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
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Telegram Settings-style 3-card Exam Hub (Card 1: {@code Full Mocks} / {@code Topic-Wise} / {@code PYQ};
 * Card 2: standalone {@code Leaderboard}; Card 3: {@code Exam Info} &amp; {@code Result History})
 * and dedicated single-category list screens with native animated duck {@link StickerEmptyView}
 * empty states, search, overflow menu, Admin {@code +} &amp; long-press menus, and
 * {@link EveExamChatRowCell} rows scrolling edge-to-edge under Liquid Glass.
 */
public class EveExamTestsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_ADMIN_ADD = 3;
    private static final int SUB_MANAGE_EXAM = 106;
    private static final int SUB_ASSEMBLE_BANK = 108;
    private static final int SUB_CREATE_WITH_GEMINI = 109;

    public static final int CATEGORY_HUB = -1;
    public static final int TEST_FILTER_ALL = 0;
    public static final int TEST_FILTER_FULL = 1;
    public static final int TEST_FILTER_TOPIC = 2;
    public static final int TEST_FILTER_PYQ = 3;

    private static final int ID_EXAM_BANNER_SLOT = 151;
    static final int ID_CAT_FULL = 161;
    static final int ID_CAT_TOPIC = 162;
    static final int ID_CAT_PYQ = 163;
    static final int ID_HUB_LEADERBOARD = 164;
    static final int ID_HUB_EXAM_INFO = 165;
    static final int ID_HUB_HISTORY = 166;
    static final int ID_HUB_SYLLABUS = 167;
    private static final int ID_RETRY = 200;
    private static final int BASE_TEST_ID = 100_000;

    private final EveExamModels.ExamSummary exam;
    private final int categoryFilter;
    private String currentUid = "";
    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    @Nullable
    private SimpleActionBarMenuItem searchItem;
    @Nullable
    private SimpleActionBarMenuItem adminAddItem;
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
    private final Set<String> downloadingOfflineKeys = new HashSet<>();
    private final Map<String, String> failedOfflineErrors = new HashMap<>();
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorMessage = "";
    private String searchQuery = "";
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
        this(exam, CATEGORY_HUB);
    }

    public EveExamTestsFragment(EveExamModels.ExamSummary exam, int initialCategoryFilter) {
        this.exam = exam;
        if (initialCategoryFilter == TEST_FILTER_ALL
                || initialCategoryFilter == TEST_FILTER_FULL
                || initialCategoryFilter == TEST_FILTER_TOPIC
                || initialCategoryFilter == TEST_FILTER_PYQ) {
            this.categoryFilter = initialCategoryFilter;
        } else {
            this.categoryFilter = CATEGORY_HUB;
        }
        try {
            String uid = EveAuthManager.getInstance().getActiveUidSync();
            if (!TextUtils.isEmpty(uid)) {
                currentUid = uid;
            }
        } catch (Throwable ignored) {
        }
    }

    public boolean isHubMode() {
        return categoryFilter == CATEGORY_HUB;
    }

    public int getCategoryFilter() {
        return categoryFilter;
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

        final boolean hubMode = isHubMode();
        final String examTitle = exam != null && !exam.examName.isEmpty() ? exam.examName : "Exam";
        final String title = hubMode ? examTitle : getTestKindFilterLabel(categoryFilter);
        final String subtitle = hubMode ? buildHubHeaderSubtitle() : examTitle;

        EveAdminUiChrome.Chrome setupChrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                title,
                subtitle,
                hubMode,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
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
                this::applyCleanTheme
        );
        chrome = setupChrome;
        listView = setupChrome.listView;
        if (!hubMode) {
            examBannerCarousel = new EveHomeBannerCarouselView(context, getResourceProvider());
            examBannerCarousel.setHostFragment(this);
            examBannerCarousel.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            refreshExamBanners(false);
        }

        boolean examAdmin = isExamAdmin();
        avatarHeader = null;
        searchItem = null;
        adminAddItem = null;
        if (simpleActionBar != null) {
            if (hubMode) {
                int menuReserveDp = examAdmin ? 64 : 16;
                avatarHeader = EveAdminUiChrome.attachAvatarActionBarHeader(
                        context,
                        simpleActionBar,
                        menuReserveDp,
                        getResourceProvider());
                if (avatarHeader != null) {
                    avatarHeader.setVerified(false);
                    avatarHeader.update(
                            exam != null ? exam.id : "",
                            examTitle,
                            subtitle,
                            exam != null ? exam.avatarUrl : "",
                            exam != null ? exam.avatarEmoji : "",
                            exam != null ? exam.avatarColor : -1);
                    avatarHeader.setOnClickListener(examAdmin
                            ? v -> openExamAdminDetail()
                            : v -> showExamInfoDialog());
                }
            }

            if (examAdmin || !hubMode) {
                SimpleActionBarMenu menu = simpleActionBar.createMenu();
                if (examAdmin) {
                    adminAddItem = menu.addItem(MENU_ADMIN_ADD, R.drawable.msg_add, getResourceProvider());
                    adminAddItem.addSubItem(SUB_CREATE_WITH_GEMINI, R.drawable.msg_bot, "Create Test with Gemini");
                    adminAddItem.addSubItem(SUB_MANAGE_EXAM, R.drawable.msg_settings, "Manage Exam");
                    adminAddItem.addSubItem(SUB_ASSEMBLE_BANK, R.drawable.msg_list, "Assemble from Question Bank");
                }
                if (!hubMode) {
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
                    searchItem.setSearchFieldHint("Search " + getTestKindFilterLabel(categoryFilter).toLowerCase(Locale.US));
                }
            }
        }

        if (!hubMode) {
            EveExamRepository repo = EveExamRepository.getInstance();
            hydrateAttemptHistory(repo.getCachedAttemptHistory());
            hydrateAttemptSessions(repo.getCachedAttemptSessions());
            if (exam != null && !TextUtils.isEmpty(exam.id)) {
                List<EveExamModels.GeneratedTestSummary> cached = repo.getCachedTestsForExam(exam.id);
                if (cached != null && !cached.isEmpty()) {
                    tests = cached;
                    liveTests.clear();
                    for (EveExamModels.GeneratedTestSummary t : tests) {
                        if (t != null && (examAdmin || t.isLive())) {
                            liveTests.add(t);
                        }
                    }
                    Collections.sort(liveTests, NATURAL_TEST_COMPARATOR);
                    loading = false;
                }
            }
        }

        applyCleanTheme();
        applyFilter("");
        fragmentView = chrome.rootView;
        if (!hubMode || examAdmin) {
            initialRefreshGate.scheduleAfterCreate(this);
        }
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

    private void applyCleanTheme() {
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
        if (isHubMode()) {
            return;
        }
        EveExamRepository repo = EveExamRepository.getInstance();
        hydrateAttemptHistory(repo.getCachedAttemptHistory());
        hydrateAttemptSessions(repo.getCachedAttemptSessions());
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
        loadTests();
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

    private String buildHubHeaderSubtitle() {
        if (exam != null && !TextUtils.isEmpty(exam.category)) {
            return exam.category.trim();
        }
        return "Mock Tests";
    }

    private boolean hasAnyEnabledCategory() {
        return exam == null || exam.enableFullTests || exam.enableTopicTests || exam.enablePyqTests;
    }

    private boolean isCategoryAllowed(int filterMode) {
        if (exam == null) {
            return true;
        }
        if (filterMode == TEST_FILTER_FULL) return exam.enableFullTests;
        if (filterMode == TEST_FILTER_TOPIC) return exam.enableTopicTests;
        if (filterMode == TEST_FILTER_PYQ) return exam.enablePyqTests;
        return hasAnyEnabledCategory();
    }

    private boolean isActiveCategoryEmpty() {
        if (categoryFilter == TEST_FILTER_TOPIC) {
            return groupedTopicRows.isEmpty();
        }
        return filteredTests.isEmpty();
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
        filteredTests.clear();
        groupedTopicRows.clear();

        if (!isHubMode() && isCategoryAllowed(categoryFilter)) {
            List<EveExamModels.GeneratedTestSummary> matched = filterTestsByKindAndQuery(liveTests, categoryFilter, searchQuery);
            if (categoryFilter == TEST_FILTER_ALL && exam != null) {
                for (EveExamModels.GeneratedTestSummary t : matched) {
                    if (t == null) continue;
                    if (t.isPyq() && !exam.enablePyqTests) continue;
                    if (t.isTopicWise() && !exam.enableTopicTests) continue;
                    if (!t.isPyq() && !t.isTopicWise() && !exam.enableFullTests) continue;
                    filteredTests.add(t);
                }
            } else {
                filteredTests.addAll(matched);
            }
            if (categoryFilter == TEST_FILTER_TOPIC) {
                String examIdForGroup = exam != null ? exam.id : "";
                groupedTopicRows.addAll(groupTopicTests(filteredTests, latestAttemptsByKey, examIdForGroup));
            }
        }

        syncHeaderSubtitle();
        updateList();
    }

    private void syncHeaderSubtitle() {
        String examTitle = exam != null && !TextUtils.isEmpty(exam.examName) ? exam.examName : "Exam";
        if (isHubMode()) {
            if (avatarHeader != null && exam != null) {
                avatarHeader.update(
                        exam.id,
                        examTitle,
                        buildHubHeaderSubtitle(),
                        exam.avatarUrl,
                        exam.avatarEmoji,
                        exam.avatarColor);
            }
            return;
        }
        if (simpleActionBar != null) {
            String sub = !searchQuery.isEmpty()
                    ? (examTitle + " \u2022 " + filteredTests.size() + " matching")
                    : examTitle;
            EveAdminUiChrome.setHeaderTitleAndSubtitle(
                    simpleActionBar,
                    getTestKindFilterLabel(categoryFilter),
                    sub);
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome == null) {
            return;
        }
        if (isHubMode()) {
            if (!hasAnyEnabledCategory()) {
                chrome.showEmptyState(
                        "No Test Categories",
                        "All test modules are currently disabled for this exam.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        null,
                        null);
            } else {
                chrome.hideEmptyState();
            }
            return;
        }
        if (!isCategoryAllowed(categoryFilter)) {
            chrome.showEmptyState(
                    getTestKindFilterLabel(categoryFilter) + " Disabled",
                    "This test category is currently disabled for this exam.",
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    null,
                    null);
        } else if (!loading && !errorMessage.isEmpty() && tests.isEmpty()) {
            chrome.showErrorState("Couldn't Load Tests", errorMessage, this::loadTests);
        } else if (!loading && errorMessage.isEmpty() && isActiveCategoryEmpty()) {
            if (!searchQuery.isEmpty()) {
                chrome.showEmptyState(
                        "No Tests Found",
                        "No matching " + getTestKindFilterLabel(categoryFilter).toLowerCase(Locale.US) + " tests found.",
                        StickerEmptyView.STICKER_TYPE_SEARCH,
                        null,
                        null);
            } else if (categoryFilter == TEST_FILTER_PYQ) {
                chrome.showEmptyState(
                        "No PYQ Papers Yet",
                        "Previous year question papers will appear here once published.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        null,
                        null);
            } else if (categoryFilter == TEST_FILTER_TOPIC) {
                chrome.showEmptyState(
                        "No Topic-Wise Tests Yet",
                        "Topic-wise practice tests will appear here once published.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        null,
                        null);
            } else if (categoryFilter == TEST_FILTER_FULL) {
                chrome.showEmptyState(
                        "No Full Mocks Yet",
                        "Full-length mock tests will appear here once published.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        null,
                        null);
            } else {
                chrome.showEmptyState(
                        "No Tests Yet",
                        "Mock tests for this exam will appear here once published.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        null,
                        null);
            }
        } else {
            chrome.hideEmptyState();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (isHubMode()) {
            fillHubItems(items);
        } else {
            fillCategoryItems(items);
        }
    }

    private void fillHubItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);
        if (exam == null) {
            return;
        }
        // Card 1: Mock Tests
        ArrayList<UItem> categoryRows = new ArrayList<>(3);
        if (exam.enableFullTests) {
            categoryRows.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_FULL,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.eve_ic_fluent_full_mocks,
                    "Full Mocks",
                    "Complete exam-pattern mock tests",
                    null));
        }
        if (exam.enableTopicTests) {
            categoryRows.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_TOPIC,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.filled_poll_multiple_24,
                    "Topic-Wise",
                    "Focused practice by syllabus topic",
                    null));
        }
        if (exam.enablePyqTests) {
            categoryRows.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_PYQ,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.eve_ic_fluent_pyq,
                    "PYQ",
                    "Previous year question papers",
                    null));
        }
        if (!categoryRows.isEmpty()) {
            items.add(UItem.asHeader("Mock Tests"));
            items.addAll(categoryRows);
        }

        // Card 2: Standalone Leaderboard card
        if (exam.enableLeaderboard) {
            if (!categoryRows.isEmpty()) {
                items.add(UItem.asShadow(null));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_HUB_LEADERBOARD,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.filled_rating_crown,
                    LocaleController.getString(R.string.EveLeaderboard),
                    "Rankings and top scores",
                    null));
        }

        // Card 3: Symmetric 3-row info card (Syllabus -> Exam Info -> Result History)
        if (!categoryRows.isEmpty() || exam.enableLeaderboard) {
            items.add(UItem.asShadow(null));
        }
        boolean hasSyllabus = exam.hasSyllabus();
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_SYLLABUS,
                IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                R.drawable.eve_ic_fluent_syllabus,
                "Syllabus",
                hasSyllabus ? "Official exam syllabus PDF" : "Not uploaded yet",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_EXAM_INFO,
                IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                R.drawable.eve_ic_fluent_info,
                "Exam Info",
                "Time limit, marking rules and access",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_HISTORY,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.eve_ic_fluent_history,
                LocaleController.getString(R.string.EveResultHistory),
                "Past attempts and scores",
                null));
        items.add(UItem.asShadow(null));
    }

    private void fillCategoryItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);
        if (exam == null || !isCategoryAllowed(categoryFilter)) {
            return;
        }
        boolean showPrimaryExtras = categoryFilter == TEST_FILTER_FULL || categoryFilter == TEST_FILTER_ALL;
        if (showPrimaryExtras && examBannerCarousel != null && !examBanners.isEmpty() && !EveExamRepository.getInstance().areBannersDisabled()) {
            if (examBannerCarousel.getParent() == null || examBannerCarousel.getParent() == listView) {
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
            if (!tests.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_RETRY,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.eve_ic_fluent_retake,
                        "Retry Loading Tests",
                        errorMessage,
                        "Retry"));
            } else {
                return;
            }
        }

        if (isActiveCategoryEmpty()) {
            return;
        }

        if (categoryFilter == TEST_FILTER_TOPIC) {
            for (int i = 0; i < groupedTopicRows.size(); i++) {
                TopicTestGroup group = groupedTopicRows.get(i);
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

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < filteredTests.size(); i++) {
            EveExamModels.GeneratedTestSummary test = filteredTests.get(i);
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

    private void openExamSyllabus() {
        if (exam == null || !exam.hasSyllabus()) {
            BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.info, "Syllabus PDF has not been uploaded yet.")
                    .show();
            return;
        }
        EvePdfHelper.downloadSyllabusPdf(
                this,
                exam.id,
                exam.examName,
                exam.syllabusUrl,
                exam.syllabusFileName);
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
        if (item == null) {
            return;
        }
        if (item.id == ID_CAT_FULL) {
            openCategory(TEST_FILTER_FULL);
            return;
        }
        if (item.id == ID_CAT_TOPIC) {
            openCategory(TEST_FILTER_TOPIC);
            return;
        }
        if (item.id == ID_CAT_PYQ) {
            openCategory(TEST_FILTER_PYQ);
            return;
        }
        if (item.id == ID_HUB_LEADERBOARD) {
            openExamLeaderboard();
            return;
        }
        if (item.id == ID_HUB_SYLLABUS) {
            openExamSyllabus();
            return;
        }
        if (item.id == ID_HUB_HISTORY) {
            EveAdminUiChrome.safePresentFragment(this, new EveResultHistoryFragment());
            return;
        }
        if (item.id == ID_HUB_EXAM_INFO) {
            showExamInfoDialog();
            return;
        }
        if (item.id == ID_RETRY) {
            loadTests();
            return;
        }
        int idx = item.id - BASE_TEST_ID;
        if (categoryFilter == TEST_FILTER_TOPIC) {
            if (idx >= 0 && idx < groupedTopicRows.size()) {
                TopicTestGroup group = groupedTopicRows.get(idx);
                if (group.isMultiPart()) {
                    showTopicPartsBottomSheet(group);
                } else if (!group.parts.isEmpty()) {
                    openTestLaunchDialog(group.parts.get(0));
                }
            }
            return;
        }
        if (idx >= 0 && idx < filteredTests.size()) {
            openTestLaunchDialog(filteredTests.get(idx));
        }
    }

    private void openCategory(int targetFilter) {
        EveAdminUiChrome.safePresentFragment(this, new EveExamTestsFragment(exam, targetFilter));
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
        if (isHubMode() || item == null || item.id < BASE_TEST_ID) {
            return false;
        }
        int idx = item.id - BASE_TEST_ID;
        EveExamModels.GeneratedTestSummary selected = null;
        if (categoryFilter == TEST_FILTER_TOPIC) {
            if (idx >= 0 && idx < groupedTopicRows.size()) {
                TopicTestGroup g = groupedTopicRows.get(idx);
                if (!g.parts.isEmpty()) selected = g.parts.get(0);
            }
        } else if (idx >= 0 && idx < filteredTests.size()) {
            selected = filteredTests.get(idx);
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
            failedOfflineErrors.remove(attemptKey);
            updateList();
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Offline copy removed").show();
            return;
        }
        if (downloadingOfflineKeys.contains(attemptKey)) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Offline download already in progress…").show();
            return;
        }
        String srcExamId = exam != null ? exam.id : target.examId;
        int fallbackMin = target.hasEffectiveDuration
                ? target.baseTimeLimitMinutes
                : (target.timeLimitMinutes > 0 ? target.timeLimitMinutes : (exam != null ? exam.timeLimitMinutes : 0));
        boolean fallbackOmr = target.hasOmrFifthOptionOverride
                ? target.omrFifthOptionEnabled
                : (exam != null && exam.omrFifthOptionEnabled);
        final String capturedUid = currentUid;
        downloadingOfflineKeys.add(attemptKey);
        failedOfflineErrors.remove(attemptKey);
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Downloading test for offline...").show();
        repo.downloadTestForOffline(attemptKey, srcExamId, target.id, fallbackMin, fallbackOmr, (qCount, err) -> {
            downloadingOfflineKeys.remove(attemptKey);
            if (destroyed || !TextUtils.equals(capturedUid, currentUid)) return;
            if (qCount == null || !TextUtils.isEmpty(err)) {
                String msg = !TextUtils.isEmpty(err) ? err : "Offline download failed.";
                failedOfflineErrors.put(attemptKey, msg);
                BulletinFactory.of(EveExamTestsFragment.this)
                        .createErrorBulletin(msg).show();
                return;
            }
            failedOfflineErrors.remove(attemptKey);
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

    public static final class ExamInfoRow {
        public final String label;
        public final String value;

        public ExamInfoRow(@NonNull String label, @NonNull String value) {
            this.label = label;
            this.value = value;
        }
    }

    @NonNull
    public static String formatExamInfoHeaderSubtitle(@NonNull EveExamModels.ExamSummary exam) {
        String category = !TextUtils.isEmpty(exam.category) ? exam.category.trim() : "General";
        String access;
        if ("premium".equalsIgnoreCase(exam.accessRule)) {
            access = "EVE Premium";
        } else if ("first_n_free".equalsIgnoreCase(exam.accessRule)) {
            access = "First " + Math.max(1, exam.freeMockLimit) + " Free";
        } else {
            access = "Free for All";
        }
        return category + " \u2022 " + access;
    }

    @NonNull
    public static String formatExamInfoMarkingScheme(@NonNull EveExamModels.ExamSummary exam) {
        String posText = "+" + org.telegram.ui.eve.admin.EveAdminModels.MarkingRules.formatCompactNumber(
                exam.marksPerQuestion > 0 ? exam.marksPerQuestion : 1.0) + " Correct";
        String rawNeg = exam.negativeMarkingText != null ? exam.negativeMarkingText.trim() : "";
        if (rawNeg.isEmpty() || "0".equals(rawNeg) || "0.0".equals(rawNeg) || "none".equalsIgnoreCase(rawNeg)) {
            return posText + " \u2022 No Negative Marking";
        }
        String negFormatted = rawNeg.startsWith("-") ? rawNeg : ("-" + rawNeg);
        return posText + " \u2022 " + negFormatted + " Negative";
    }

    @NonNull
    public static List<ExamInfoRow> buildExamInfoRows(
            @NonNull EveExamModels.ExamSummary exam,
            @Nullable List<EveExamModels.GeneratedTestSummary> liveTestList) {
        return buildExamInfoRows(exam, liveTestList, null);
    }

    @NonNull
    public static List<ExamInfoRow> buildExamInfoRows(
            @NonNull EveExamModels.ExamSummary exam,
            @Nullable List<EveExamModels.GeneratedTestSummary> liveTestList,
            @Nullable Integer subExamCountOverride) {
        List<ExamInfoRow> rows = new ArrayList<>();

        // 1. Duration (+ Option E extra minutes when enabled)
        String duration = Math.max(0, exam.timeLimitMinutes) + " min";
        if (exam.omrFifthOptionEnabled && exam.extraMinutesForE > 0) {
            duration += " (+" + exam.extraMinutesForE + " min Option E)";
        }
        rows.add(new ExamInfoRow("Duration", duration));

        // 2. Questions & Marks
        String totalMarksText = org.telegram.ui.eve.admin.EveAdminModels.MarkingRules.formatCompactNumber(exam.totalMarks);
        String qLabel = exam.questionCount == 1 ? "Question" : "Questions";
        rows.add(new ExamInfoRow("Questions & Marks", exam.questionCount + " " + qLabel + " \u2022 " + totalMarksText + " Marks"));

        // 3. Marking Scheme (+correct & -negative)
        rows.add(new ExamInfoRow("Marking Scheme", formatExamInfoMarkingScheme(exam)));

        // 4. OMR 5th Option (only when enabled)
        if (exam.omrFifthOptionEnabled) {
            String blankPen = !TextUtils.isEmpty(exam.blankPenaltyText) ? exam.blankPenaltyText.trim() : "0";
            String disq = org.telegram.ui.eve.admin.EveAdminModels.MarkingRules.formatCompactNumber(exam.disqualifyBlankPct);
            String omrValue = "Blank penalty: " + blankPen + " \u2022 >" + disq + "% unmarked disqualifies";
            rows.add(new ExamInfoRow("OMR 5th Option (Option E)", omrValue));
        }

        // 5. Sub-Exams (for parent exams) OR Live Tests (with compact breakdown when loaded)
        if (subExamCountOverride != null) {
            rows.add(new ExamInfoRow("Sub-Exams", String.valueOf(Math.max(0, subExamCountOverride))));
        } else {
            int listSize = liveTestList != null ? liveTestList.size() : 0;
            int totalLive = Math.max(listSize, exam.liveTestCount);
            String liveText = String.valueOf(totalLive);
            if (liveTestList != null && !liveTestList.isEmpty()) {
                int fullCnt = 0;
                int topicCnt = 0;
                int pyqCnt = 0;
                for (EveExamModels.GeneratedTestSummary t : liveTestList) {
                    if (t == null) continue;
                    if (t.isPyq()) {
                        pyqCnt++;
                    } else if (t.isTopicWise()) {
                        topicCnt++;
                    } else {
                        fullCnt++;
                    }
                }
                List<String> parts = new ArrayList<>(3);
                if (fullCnt > 0) parts.add("Full: " + fullCnt);
                if (topicCnt > 0) parts.add("Topic: " + topicCnt);
                if (pyqCnt > 0) parts.add("PYQ: " + pyqCnt);
                if (!parts.isEmpty()) {
                    liveText += " (" + TextUtils.join(" \u2022 ", parts) + ")";
                }
            }
            rows.add(new ExamInfoRow("Live Tests", liveText));
        }

        // 6. Target Exam Date (only when non-empty)
        if (!TextUtils.isEmpty(exam.targetExamDate)) {
            rows.add(new ExamInfoRow("Target Exam Date", exam.targetExamDate.trim()));
        }

        return rows;
    }

    private void showExamInfoDialog() {
        if (exam == null) {
            return;
        }
        showExamInfoBottomSheet(this, exam, liveTests, null, null);
    }

    public static void showExamInfoBottomSheet(
            @NonNull BaseFragment host,
            @NonNull EveExamModels.ExamSummary targetExam,
            @Nullable List<EveExamModels.GeneratedTestSummary> liveTestList,
            @Nullable Integer subExamCountOverride,
            @Nullable Runnable onOpenSyllabus) {
        Activity activity = host.getParentActivity();
        if (activity == null || activity.isFinishing()) {
            return;
        }
        Theme.ResourcesProvider rp = host.getResourceProvider();
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int textBlack = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int textGray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int dividerColor = Theme.getColor(Theme.key_divider, rp);
        int accentColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);

        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(Theme.createRoundRectDrawable(dp(20), dp(20), 0, 0, grayBg));

        // Subtle drag handle pill (matches official Telegram 13.x BottomSheets)
        View handle = new View(activity);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), ColorUtils.setAlphaComponent(textGray, 90)));
        outer.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 8));

        ScrollView scrollView = new ScrollView(activity);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, 0, 0, dp(16));

        // Header: Centered avatar/emoji + bold exam title + concise Category • Access subtitle
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER_HORIZONTAL);
        header.setPadding(dp(24), dp(8), dp(24), dp(16));

        AvatarDrawable avatarDrawable = new AvatarDrawable();
        BackupImageView avatarView = new BackupImageView(activity);
        EveAdminAvatarChrome.bindExamAvatar(
                avatarView,
                avatarDrawable,
                targetExam.id,
                targetExam.examName,
                targetExam.avatarUrl,
                targetExam.avatarEmoji,
                targetExam.avatarColor,
                56,
                rp);
        header.addView(avatarView, LayoutHelper.createLinear(56, 56, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

        TextView titleView = new TextView(activity);
        titleView.setText(EveAnimatedEmojiHelper.decode(targetExam.examName, titleView.getPaint().getFontMetricsInt()));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(textBlack);
        titleView.setGravity(Gravity.CENTER);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subtitleView = new TextView(activity);
        subtitleView.setText(formatExamInfoHeaderSubtitle(targetExam));
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        subtitleView.setTextColor(textGray);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

        body.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Grouped white card with 16dp rounded corners (matches Telegram 13.x Profile info card)
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));

        List<ExamInfoRow> rows = buildExamInfoRows(targetExam, liveTestList, subExamCountOverride);
        int hairlinePx = Math.max(1, dp(0.5f));
        for (int i = 0; i < rows.size(); i++) {
            ExamInfoRow row = rows.get(i);
            LinearLayout rowLayout = new LinearLayout(activity);
            rowLayout.setOrientation(LinearLayout.VERTICAL);
            rowLayout.setPadding(dp(16), dp(11), dp(16), dp(11));

            TextView valueTv = new TextView(activity);
            valueTv.setText(row.value);
            valueTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            valueTv.setTextColor(textBlack);
            rowLayout.addView(valueTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView labelTv = new TextView(activity);
            labelTv.setText(row.label);
            labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            labelTv.setTextColor(textGray);
            rowLayout.addView(labelTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            card.addView(rowLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            if (i < rows.size() - 1) {
                View rowDivider = new View(activity);
                rowDivider.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, hairlinePx);
                divLp.setMargins(dp(16), 0, dp(16), 0);
                card.addView(rowDivider, divLp);
            }
        }

        body.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 0));

        scrollView.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        outer.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 1f));

        BottomSheet sheet = new BottomSheet(activity, false, rp) {
            {
                shadowDrawable = new ColorDrawable(Color.TRANSPARENT);
            }
        };
        sheet.setCustomView(outer);
        sheet.setApplyTopPadding(false);
        sheet.setApplyBottomPadding(false);
        sheet.useBackgroundTopPadding = false;
        sheet.setBackgroundColorKey(Theme.key_windowBackgroundGray);
        sheet.fixNavigationBarKey(Theme.key_windowBackgroundGray);

        if (onOpenSyllabus != null && targetExam.hasSyllabus()) {
            BottomSheet.BottomSheetCell syllabusCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
            syllabusCell.setTextAndIcon("View Syllabus PDF", R.drawable.eve_ic_fluent_syllabus);
            syllabusCell.setTextColor(accentColor);
            syllabusCell.setIconColor(accentColor);
            syllabusCell.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    dp(16), cardBg, Theme.getColor(Theme.key_listSelector, rp)));
            syllabusCell.setOnClickListener(v -> {
                sheet.dismiss();
                onOpenSyllabus.run();
            });
            body.addView(syllabusCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 10, 16, 0));
        }

        host.showDialog(sheet);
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

    public static final class LaunchDialogSpec {
        public final String title;
        public final String subtitle;
        public final String questionsText;
        public final String maxMarksText;
        public final String durationText;
        public final String durationDetailText;
        public final String markingShortText;
        public final String wrongRuleDetailText;
        public final boolean rulesUnavailable;
        public final String rulesWarningText;
        public final boolean omrEnabled;
        public final String omrOptionEPenaltyText;
        public final String omrBlankPenaltyText;
        public final String omrDisqualificationText;
        public final String omrExplanationText;
        public final String statusLabel;
        public final String activeSessionNote;
        public final String primaryActionLabel;
        public final boolean allowTutorMode;
        public final boolean hasOfflineCopy;
        public final boolean downloadInProgress;
        public final String offlineStatusText;
        public final String offlineActionLabel;
        public final String compactMetadata;
        public final boolean hasActiveSession;
        public final boolean hasPastAttempt;

        public LaunchDialogSpec(
                String title,
                String subtitle,
                String questionsText,
                String maxMarksText,
                String durationText,
                String durationDetailText,
                String markingShortText,
                String wrongRuleDetailText,
                boolean rulesUnavailable,
                String rulesWarningText,
                boolean omrEnabled,
                String omrOptionEPenaltyText,
                String omrBlankPenaltyText,
                String omrDisqualificationText,
                String omrExplanationText,
                String statusLabel,
                String activeSessionNote,
                String primaryActionLabel,
                boolean allowTutorMode,
                boolean hasOfflineCopy,
                boolean downloadInProgress,
                String offlineStatusText,
                String offlineActionLabel,
                String compactMetadata,
                boolean hasActiveSession,
                boolean hasPastAttempt) {
            this.title = title;
            this.subtitle = subtitle;
            this.questionsText = questionsText;
            this.maxMarksText = maxMarksText;
            this.durationText = durationText;
            this.durationDetailText = durationDetailText;
            this.markingShortText = markingShortText;
            this.wrongRuleDetailText = wrongRuleDetailText;
            this.rulesUnavailable = rulesUnavailable;
            this.rulesWarningText = rulesWarningText;
            this.omrEnabled = omrEnabled;
            this.omrOptionEPenaltyText = omrOptionEPenaltyText;
            this.omrBlankPenaltyText = omrBlankPenaltyText;
            this.omrDisqualificationText = omrDisqualificationText;
            this.omrExplanationText = omrExplanationText;
            this.statusLabel = statusLabel;
            this.activeSessionNote = activeSessionNote;
            this.primaryActionLabel = primaryActionLabel;
            this.allowTutorMode = allowTutorMode;
            this.hasOfflineCopy = hasOfflineCopy;
            this.downloadInProgress = downloadInProgress;
            this.offlineStatusText = offlineStatusText;
            this.offlineActionLabel = offlineActionLabel;
            this.compactMetadata = compactMetadata;
            this.hasActiveSession = hasActiveSession;
            this.hasPastAttempt = hasPastAttempt;
        }
    }

    private static long gcdLong(long a, long b) {
        long x = Math.abs(a);
        long y = Math.abs(b);
        while (y != 0L) {
            long t = x % y;
            x = y;
            y = t;
        }
        return x == 0L ? 1L : x;
    }

    @NonNull
    private static String formatReducedRational(long num, long den) {
        if (den <= 0L) return "";
        if (num == 0L) return "0";
        long g = gcdLong(num, den);
        long rn = num / g;
        long rd = den / g;
        return rd == 1L ? String.valueOf(rn) : (rn + "/" + rd);
    }

    @NonNull
    private static String formatAbsoluteMarksDeduction(int mpqNum, int mpqDen, int penNum, int penDen) {
        if (mpqNum <= 0 || mpqDen <= 0 || penNum < 0 || penDen <= 0) return "";
        if (penNum == 0) return "0";
        return formatReducedRational((long) mpqNum * (long) penNum, (long) mpqDen * (long) penDen);
    }

    @Nullable
    private static int[] parseDisplayRational(@Nullable String raw) {
        if (raw == null) return null;
        String t = raw.trim().toLowerCase(Locale.US);
        if (t.isEmpty() || "0".equals(t) || "0.0".equals(t) || "0.00".equals(t) || "none".equals(t)) {
            return new int[] { 0, 1 };
        }
        if (t.startsWith("-")) {
            t = t.substring(1).trim();
        }
        if (t.contains("/")) {
            String[] parts = t.split("/");
            if (parts.length != 2) return null;
            try {
                int n = Integer.parseInt(parts[0].trim());
                int d = Integer.parseInt(parts[1].trim());
                if (n < 0 || d <= 0) return null;
                long g = gcdLong(n, d);
                return new int[] { (int) (n / g), (int) (d / g) };
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        try {
            double v = Double.parseDouble(t);
            if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) return null;
            long scale = 1_000_000L;
            long n = Math.round(v * scale);
            long g = gcdLong(n, scale);
            return new int[] { (int) (n / g), (int) (scale / g) };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @NonNull
    private static String formatDurationValue(int effectiveMinutes, int effectiveSeconds) {
        if (effectiveSeconds <= 0) {
            return "Untimed";
        }
        if (effectiveSeconds % 60 == 0) {
            return (effectiveSeconds / 60) + " min";
        }
        int m = effectiveSeconds / 60;
        int s = effectiveSeconds % 60;
        if (m <= 0) {
            return s + " sec";
        }
        return m + " min " + s + " sec";
    }

    @NonNull
    private static String formatPenaltyLabel(int mpqNum, int mpqDen, int penNum, int penDen, @Nullable String rawRatio) {
        if (penNum == 0) {
            return "None (0)";
        }
        String abs = formatAbsoluteMarksDeduction(mpqNum, mpqDen, penNum, penDen);
        if (abs.isEmpty()) {
            return "Unavailable";
        }
        String ratio = formatReducedRational(penNum, penDen);
        boolean isUnitMpq = (mpqNum == mpqDen);
        if (!isUnitMpq && !ratio.isEmpty()) {
            String shownRatio = (rawRatio != null && !rawRatio.trim().isEmpty()) ? rawRatio.trim() : ratio;
            return "-" + abs + " mark (" + shownRatio + " ratio)";
        }
        return "-" + abs + " mark";
    }

    @NonNull
    public static LaunchDialogSpec buildLaunchDialogSpec(
            @Nullable EveExamModels.ExamSummary exam,
            @NonNull EveExamModels.GeneratedTestSummary selected,
            @Nullable EveExamModels.AttemptSessionSummary activeSession,
            @Nullable EveExamModels.AttemptResult pastAttempt,
            boolean hasOfflineCopy,
            boolean downloadInProgress,
            @Nullable String offlineError) {
        String title = selected.getDisplayTitle();
        List<String> subParts = new ArrayList<>(3);
        String exName = exam != null && !TextUtils.isEmpty(exam.examName) ? exam.examName.trim() : selected.examName.trim();
        if (!TextUtils.isEmpty(exName)) subParts.add(exName);
        subParts.add(selected.getTestKindDisplayLabel());
        if (!TextUtils.isEmpty(selected.topicTitle) && !title.toLowerCase(Locale.US).contains(selected.topicTitle.trim().toLowerCase(Locale.US))) {
            subParts.add(selected.topicTitle.trim());
        }
        String subtitle = TextUtils.join(" \u2022 ", subParts);

        final boolean hasActive = activeSession != null;
        final boolean hasPast = pastAttempt != null;
        final boolean allowTutor = selected.isTopicWise() || selected.isPyq();

        String statusLabel = "";
        String activeNote = "";
        String primaryLabel = hasActive ? "Resume" : (hasPast ? "Restart" : "Start Test");
        if (hasActive) {
            statusLabel = "Attempt in progress";
            activeNote = "Active attempt uses the rules frozen when it started. Current catalog details are shown above.";
        } else if (hasPast) {
            statusLabel = pastAttempt.counted == 0 ? "Completed earlier \u2022 Non-ranked" : "Completed earlier";
        }

        String offlineStatus;
        String offlineAction;
        if (downloadInProgress) {
            offlineStatus = "Downloading for offline\u2026";
            offlineAction = "Downloading\u2026";
        } else if (hasOfflineCopy) {
            offlineStatus = "Available offline";
            offlineAction = "Remove Offline Copy";
        } else if (!TextUtils.isEmpty(offlineError)) {
            offlineStatus = "Download failed: " + offlineError.trim();
            offlineAction = "Retry Offline Download";
        } else {
            offlineStatus = "Not downloaded for offline";
            offlineAction = "Download for Offline";
        }

        EveExamModels.EffectiveMarkingRules testRules = selected.markingRules;
        boolean rulesMalformed = (testRules != null && testRules.malformed)
                || !TextUtils.isEmpty(selected.markingRulesError);

        if (rulesMalformed) {
            String qText = selected.questionCount > 0 ? String.valueOf(selected.questionCount) : "Unavailable";
            String warn = "Warning: Scoring rules for this paper could not be verified. Check server details before starting.";
            String compact = (selected.questionCount > 0 ? (selected.questionCount + " Questions") : "Questions unavailable")
                    + " \u2022 Duration unavailable \u2022 Rules unavailable";
            return new LaunchDialogSpec(
                    title, subtitle, qText, "Unavailable", "Unavailable", "",
                    "Unavailable", "Authoritative scoring metadata is malformed or incomplete.",
                    true, warn, false, "", "", "", "",
                    statusLabel, activeNote, primaryLabel, allowTutor,
                    hasOfflineCopy, downloadInProgress, offlineStatus, offlineAction,
                    compact, hasActive, hasPast);
        }

        int qCount = selected.questionCount > 0
                ? selected.questionCount
                : (testRules != null && testRules.hasQuestionCount && testRules.questionCount > 0
                        ? testRules.questionCount
                        : (exam != null && exam.questionCount > 0 ? exam.questionCount : 0));
        String qText = qCount > 0 ? String.valueOf(qCount) : "Unavailable";

        boolean omrEnabled;
        if (testRules != null && testRules.hasOmrFifthOptionEnabled) {
            omrEnabled = testRules.omrFifthOptionEnabled;
        } else if (selected.hasOmrFifthOptionOverride) {
            omrEnabled = selected.omrFifthOptionEnabled;
        } else {
            omrEnabled = exam != null && exam.omrFifthOptionEnabled;
        }

        int mpqNum = 1;
        int mpqDen = 1;
        boolean hasMpq = false;
        if (testRules != null && testRules.hasMarksPerQuestion && testRules.marksPerQuestionNum > 0 && testRules.marksPerQuestionDen > 0) {
            mpqNum = testRules.marksPerQuestionNum;
            mpqDen = testRules.marksPerQuestionDen;
            hasMpq = true;
        } else if (testRules != null && testRules.hasTotalMarks && testRules.totalMarks > 0 && qCount > 0) {
            int[] totalRat = parseDisplayRational(EveAdminModels.MarkingRules.formatCompactNumber(testRules.totalMarks));
            if (totalRat != null && totalRat[0] > 0) {
                long num = totalRat[0];
                long den = (long) totalRat[1] * (long) qCount;
                long g = gcdLong(num, den);
                mpqNum = (int) (num / g);
                mpqDen = (int) (den / g);
                hasMpq = true;
            }
        } else if (exam != null && exam.marksPerQuestion > 0) {
            int[] derived = parseDisplayRational(String.valueOf(exam.marksPerQuestion));
            if (derived != null && derived[0] > 0) {
                mpqNum = derived[0];
                mpqDen = derived[1];
                hasMpq = true;
            }
        }

        String maxMarksText = "Unavailable";
        if (testRules != null && testRules.hasTotalMarks && testRules.totalMarks > 0) {
            maxMarksText = EveAdminModels.MarkingRules.formatCompactNumber(testRules.totalMarks);
        } else if (hasMpq && qCount > 0) {
            maxMarksText = formatReducedRational((long) qCount * (long) mpqNum, mpqDen);
        } else if (testRules == null && exam != null && exam.totalMarks > 0) {
            maxMarksText = EveAdminModels.MarkingRules.formatCompactNumber(exam.totalMarks);
        }

        int extraMinForE = 0;
        if (omrEnabled) {
            if (testRules != null && testRules.hasExtraMinutesForE) {
                extraMinForE = Math.max(0, testRules.extraMinutesForE);
            } else if (selected.extraMinutesForE > 0) {
                extraMinForE = selected.extraMinutesForE;
            } else if (testRules == null && !selected.hasOmrFifthOptionOverride && exam != null && exam.extraMinutesForE > 0) {
                extraMinForE = exam.extraMinutesForE;
            }
        }

        String durationText;
        String durationDetail = "";
        if (selected.hasEffectiveDuration) {
            durationText = formatDurationValue(selected.effectiveTimeLimitMinutes, selected.effectiveTimeLimitSeconds);
            if (selected.effectiveTimeLimitSeconds > 0 && omrEnabled && extraMinForE > 0
                    && selected.baseTimeLimitMinutes > 0
                    && selected.effectiveTimeLimitMinutes == selected.baseTimeLimitMinutes + extraMinForE) {
                durationDetail = selected.baseTimeLimitMinutes + " min + " + extraMinForE + " min Option E";
            }
        } else if (selected.timeLimitMinutes > 0) {
            durationText = selected.timeLimitMinutes + " min";
        } else if (exam != null && exam.timeLimitMinutes > 0) {
            if (omrEnabled && extraMinForE > 0) {
                int eff = exam.timeLimitMinutes + extraMinForE;
                durationText = eff + " min";
                durationDetail = exam.timeLimitMinutes + " min + " + extraMinForE + " min Option E";
            } else {
                durationText = exam.timeLimitMinutes + " min";
            }
        } else {
            durationText = "Unavailable";
        }

        int wrongNum = 0;
        int wrongDen = 1;
        String wrongRawRatio = "";
        boolean hasWrongRule = false;
        if (testRules != null && testRules.hasWrongPenalty && testRules.wrongPenaltyDen > 0 && testRules.wrongPenaltyNum >= 0) {
            wrongNum = testRules.wrongPenaltyNum;
            wrongDen = testRules.wrongPenaltyDen;
            wrongRawRatio = testRules.wrongPenaltyText;
            hasWrongRule = true;
        } else if (testRules == null && exam != null && exam.negativeMarkingText != null && !exam.negativeMarkingText.trim().isEmpty()) {
            int[] parsedNeg = parseDisplayRational(exam.negativeMarkingText);
            if (parsedNeg != null) {
                wrongNum = parsedNeg[0];
                wrongDen = parsedNeg[1];
                wrongRawRatio = exam.negativeMarkingText.trim();
                hasWrongRule = true;
            }
        }

        String posLabel = hasMpq ? ("+" + formatReducedRational(mpqNum, mpqDen)) : "Unavailable";
        String negShort;
        String wrongDetail;
        if (hasMpq && hasWrongRule) {
            if (wrongNum == 0) {
                negShort = "No Negative";
                wrongDetail = "Correct: " + posLabel + " \u2022 Wrong: None (0)";
            } else {
                String absNeg = formatAbsoluteMarksDeduction(mpqNum, mpqDen, wrongNum, wrongDen);
                negShort = "-" + absNeg;
                wrongDetail = "Correct: " + posLabel + " \u2022 Wrong: " + formatPenaltyLabel(mpqNum, mpqDen, wrongNum, wrongDen, wrongRawRatio);
            }
        } else if (hasMpq && testRules != null) {
            negShort = "No Negative";
            wrongDetail = "Correct: " + posLabel + " \u2022 Wrong: None (0)";
        } else {
            negShort = "Unavailable";
            wrongDetail = "Marking scheme unavailable.";
        }
        String markingShort = (hasMpq && !"Unavailable".equals(negShort))
                ? (posLabel + " / " + ("No Negative".equals(negShort) ? "0" : negShort))
                : negShort;

        String omrEText = "";
        String omrBlankText = "";
        String omrDisqText = "";
        String omrExplain = "";
        if (omrEnabled) {
            int eNum = 0, eDen = 1;
            String eRaw = "0";
            if (testRules != null && testRules.hasExplicitEPenalty && testRules.explicitEPenaltyDen > 0 && testRules.explicitEPenaltyNum >= 0) {
                eNum = testRules.explicitEPenaltyNum;
                eDen = testRules.explicitEPenaltyDen;
                eRaw = testRules.explicitEPenaltyText;
            }
            int bNum = 0, bDen = 1;
            String bRaw = "0";
            boolean hasBlankRule = false;
            if (testRules != null && testRules.hasBlankPenalty && testRules.blankPenaltyDen > 0 && testRules.blankPenaltyNum >= 0) {
                bNum = testRules.blankPenaltyNum;
                bDen = testRules.blankPenaltyDen;
                bRaw = testRules.blankPenaltyText;
                hasBlankRule = true;
            } else if (testRules == null && exam != null && !TextUtils.isEmpty(exam.blankPenaltyText)) {
                int[] parsedBlank = parseDisplayRational(exam.blankPenaltyText);
                if (parsedBlank != null) {
                    bNum = parsedBlank[0];
                    bDen = parsedBlank[1];
                    bRaw = exam.blankPenaltyText.trim();
                    hasBlankRule = true;
                }
            }
            double dqPct = (testRules != null && testRules.hasDisqualifyBlankPct)
                    ? testRules.disqualifyBlankPct
                    : (exam != null ? exam.disqualifyBlankPct : 10.0);
            String dqStr = EveAdminModels.MarkingRules.formatCompactNumber(dqPct);

            omrEText = hasMpq
                    ? (eNum == 0 ? "0 (no penalty)" : formatPenaltyLabel(mpqNum, mpqDen, eNum, eDen, eRaw))
                    : "Unavailable";
            omrBlankText = (hasMpq && hasBlankRule)
                    ? (bNum == 0 ? "0 (no penalty)" : formatPenaltyLabel(mpqNum, mpqDen, bNum, bDen, bRaw))
                    : (hasMpq ? "0 (no penalty)" : "Unavailable");
            omrDisqText = ">" + dqStr + "% completely blank disqualifies";
            omrExplain = "Mark Option E for \"Question Not Attempted\". Option E penalty: " + omrEText
                    + ". Leaving a question completely blank is different from Option E — blank penalty: " + omrBlankText
                    + " (" + omrDisqText + ").";
            if (extraMinForE > 0) {
                omrExplain += " Includes +" + extraMinForE + " min extra time for Option E.";
            }
        }

        String compactDuration = "Untimed".equals(durationText)
                ? "Untimed"
                : ("Unavailable".equals(durationText) ? "Duration unavailable" : durationText.replace(" min", " Min"));
        String compact = (qCount > 0 ? (qCount + " Questions") : "Questions unavailable")
                + " \u2022 " + compactDuration
                + " \u2022 " + ("No Negative".equals(negShort) ? "No Negative" : ("Unavailable".equals(negShort) ? "Marking unavailable" : (negShort + " Negative")));

        return new LaunchDialogSpec(
                title, subtitle, qText, maxMarksText, durationText, durationDetail,
                markingShort, wrongDetail, false, "",
                omrEnabled, omrEText, omrBlankText, omrDisqText, omrExplain,
                statusLabel, activeNote, primaryLabel, allowTutor,
                hasOfflineCopy, downloadInProgress, offlineStatus, offlineAction,
                compact, hasActive, hasPast);
    }

    @NonNull
    public static String buildLaunchDialogMetadata(
            @Nullable EveExamModels.ExamSummary exam,
            @NonNull EveExamModels.GeneratedTestSummary selected) {
        return buildLaunchDialogSpec(exam, selected, null, null, false, false, null).compactMetadata;
    }

    private LinearLayout createLaunchMetricCell(
            Activity activity,
            String label,
            String value,
            @Nullable String subText,
            Theme.ResourcesProvider rp) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView labelTv = new TextView(activity);
        labelTv.setText(label);
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        labelTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        cell.addView(labelTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView valueTv = new TextView(activity);
        valueTv.setText(value);
        valueTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        valueTv.setTypeface(AndroidUtilities.bold());
        valueTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        cell.addView(valueTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        if (!TextUtils.isEmpty(subText)) {
            TextView subTv = new TextView(activity);
            subTv.setText(subText);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            subTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            cell.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
        }

        cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        cell.setContentDescription(label + ": " + value + (!TextUtils.isEmpty(subText) ? (", " + subText) : ""));
        return cell;
    }

    private void openTestLaunchDialog(EveExamModels.GeneratedTestSummary selected) {
        Activity activity = getParentActivity();
        if (activity == null || selected == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final EveExamRepository repo = EveExamRepository.getInstance();
        final String attemptKey = EveExamModels.buildAttemptKey(exam != null ? exam.id : selected.examId, selected.id);
        EveExamModels.AttemptResult pastAttempt = latestAttemptsByKey.get(attemptKey);
        EveExamModels.AttemptSessionSummary activeSession = activeSessionsByKey.get(attemptKey);
        if (activeSession == null) {
            activeSession = repo.getActiveSessionForKey(attemptKey);
        }
        final boolean hasActiveSession = activeSession != null;
        final boolean isDownloadedNow = repo.hasOfflineTest(attemptKey);
        final boolean isDownloadingNow = downloadingOfflineKeys.contains(attemptKey);
        final String offlineErr = failedOfflineErrors.get(attemptKey);

        final LaunchDialogSpec spec = buildLaunchDialogSpec(
                exam, selected, activeSession, pastAttempt, isDownloadedNow, isDownloadingNow, offlineErr);

        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int textBlack = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int textGray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int dividerColor = Theme.getColor(Theme.key_divider, rp);
        int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int primaryColor = hasActiveSession
                ? Theme.getColor(Theme.key_color_orange, rp)
                : (pastAttempt != null ? Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp) : accentBlue);
        int redColor = Theme.getColor(Theme.key_text_RedRegular, rp);
        int hairlinePx = Math.max(1, dp(0.5f));

        // Telegram 13.x BottomSheet hierarchy: solid root grayBg, drag handle, ScrollView, transparent body, rounded white cards.
        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(Theme.createRoundRectDrawable(dp(20), dp(20), 0, 0, grayBg));

        View handle = new View(activity);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), ColorUtils.setAlphaComponent(textGray, 90)));
        outer.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 6));

        ScrollView scrollView = new ScrollView(activity);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(4), 0, dp(12));

        // Header: Title + Exam/Kind/Topic subtitle + optional non-color-only status line
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(20), dp(6), dp(20), dp(12));

        TextView titleView = EveAnimatedEmojiHelper.createEmojiTextView(activity);
        EveAnimatedEmojiHelper.bindText(titleView, spec.title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(textBlack);
        header.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(spec.subtitle)) {
            TextView subView = new TextView(activity);
            subView.setText(spec.subtitle);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            subView.setTextColor(textGray);
            header.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));
        }

        if (!TextUtils.isEmpty(spec.statusLabel)) {
            TextView statusView = new TextView(activity);
            statusView.setText("\u25CF " + spec.statusLabel);
            statusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            statusView.setTypeface(AndroidUtilities.bold());
            statusView.setTextColor(primaryColor);
            header.addView(statusView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }
        body.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (spec.rulesUnavailable) {
            TextInfoPrivacyCell warnCell = new TextInfoPrivacyCell(activity, 20, rp);
            warnCell.setText(spec.rulesWarningText);
            warnCell.setTextColor(redColor);
            body.addView(warnCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
        }

        // Scannable 2x2 grouped overview card (Questions, Max Marks, Duration, Marking)
        LinearLayout metricsCard = new LinearLayout(activity);
        metricsCard.setOrientation(LinearLayout.VERTICAL);
        metricsCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));

        LinearLayout row1 = new LinearLayout(activity);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(createLaunchMetricCell(activity, LocaleController.getString(R.string.EveLaunchQuestions), spec.questionsText, null, rp),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        View vDiv1 = new View(activity);
        vDiv1.setBackgroundColor(dividerColor);
        row1.addView(vDiv1, new LinearLayout.LayoutParams(hairlinePx, LayoutHelper.MATCH_PARENT));
        row1.addView(createLaunchMetricCell(activity, LocaleController.getString(R.string.EveLaunchMaxMarks), spec.maxMarksText, null, rp),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        metricsCard.addView(row1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        View hDiv = new View(activity);
        hDiv.setBackgroundColor(dividerColor);
        LinearLayout.LayoutParams hDivLp = new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, hairlinePx);
        hDivLp.setMargins(dp(12), 0, dp(12), 0);
        metricsCard.addView(hDiv, hDivLp);

        LinearLayout row2 = new LinearLayout(activity);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(createLaunchMetricCell(activity, LocaleController.getString(R.string.EveLaunchDuration), spec.durationText, spec.durationDetailText, rp),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        View vDiv2 = new View(activity);
        vDiv2.setBackgroundColor(dividerColor);
        row2.addView(vDiv2, new LinearLayout.LayoutParams(hairlinePx, LayoutHelper.MATCH_PARENT));
        row2.addView(createLaunchMetricCell(activity, LocaleController.getString(R.string.EveLaunchMarking), spec.markingShortText, null, rp),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        metricsCard.addView(row2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Progressive disclosure: expandable "Rules & OMR Details"
        View rulesDiv = new View(activity);
        rulesDiv.setBackgroundColor(dividerColor);
        metricsCard.addView(rulesDiv, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, hairlinePx));

        final boolean[] rulesExpanded = new boolean[] { false };
        TextView rulesToggle = new TextView(activity);
        rulesToggle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        rulesToggle.setTypeface(AndroidUtilities.bold());
        rulesToggle.setTextColor(accentBlue);
        rulesToggle.setGravity(Gravity.CENTER_VERTICAL);
        rulesToggle.setMinimumHeight(dp(44));
        rulesToggle.setPadding(dp(14), dp(8), dp(14), dp(8));

        LinearLayout rulesContent = new LinearLayout(activity);
        rulesContent.setOrientation(LinearLayout.VERTICAL);
        rulesContent.setPadding(dp(14), 0, dp(14), dp(12));
        rulesContent.setVisibility(View.GONE);

        TextView wrongDetailTv = new TextView(activity);
        wrongDetailTv.setText("\u2022 " + spec.wrongRuleDetailText);
        wrongDetailTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        wrongDetailTv.setLineSpacing(dp(2), 1f);
        wrongDetailTv.setTextColor(textBlack);
        rulesContent.addView(wrongDetailTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (spec.omrEnabled && !TextUtils.isEmpty(spec.omrExplanationText)) {
            TextView omrTv = new TextView(activity);
            omrTv.setText("\u2022 " + LocaleController.getString(R.string.EveLaunchOmrHeader) + ": " + spec.omrExplanationText);
            omrTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            omrTv.setLineSpacing(dp(2), 1f);
            omrTv.setTextColor(textBlack);
            rulesContent.addView(omrTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }

        TextView offlineTv = new TextView(activity);
        offlineTv.setText("\u2022 Offline: " + spec.offlineStatusText);
        offlineTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        offlineTv.setTextColor(TextUtils.isEmpty(offlineErr) ? textGray : redColor);
        rulesContent.addView(offlineTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        if (!TextUtils.isEmpty(spec.activeSessionNote)) {
            TextView frozenTv = new TextView(activity);
            frozenTv.setText("\u2022 Note: " + spec.activeSessionNote);
            frozenTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            frozenTv.setTextColor(textGray);
            rulesContent.addView(frozenTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }

        Runnable syncRulesToggle = () -> {
            String base = LocaleController.getString(R.string.EveLaunchRulesDetails);
            rulesToggle.setText(base + (rulesExpanded[0] ? "  \u25B4" : "  \u25BE"));
            rulesToggle.setContentDescription(base + (rulesExpanded[0] ? ", expanded. Tap to collapse." : ", collapsed. Tap to expand."));
            rulesContent.setVisibility(rulesExpanded[0] ? View.VISIBLE : View.GONE);
        };
        syncRulesToggle.run();
        rulesToggle.setOnClickListener(v -> {
            rulesExpanded[0] = !rulesExpanded[0];
            syncRulesToggle.run();
        });
        metricsCard.addView(rulesToggle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        metricsCard.addView(rulesContent, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        body.addView(metricsCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 10));

        // Grouped options card (Language + eligible Topic/PYQ Mode)
        final String[] pickedLang = new String[] {
                repo.resolveInitialLanguageForExam(exam, attemptKey)
        };
        final boolean showLangRow = (exam == null || !exam.isHindiOnly());
        final boolean allowTutorMode = spec.allowTutorMode;
        final boolean[] pickedTutor = new boolean[] { false };
        final TextInfoPrivacyCell tutorNoticeCell = new TextInfoPrivacyCell(activity, 20, rp);
        tutorNoticeCell.setVisibility(View.GONE);

        if (showLangRow || allowTutorMode) {
            LinearLayout optsCard = new LinearLayout(activity);
            optsCard.setOrientation(LinearLayout.VERTICAL);
            optsCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));

            if (showLangRow) {
                LinearLayout langRow = new LinearLayout(activity);
                langRow.setOrientation(LinearLayout.HORIZONTAL);
                langRow.setGravity(Gravity.CENTER_VERTICAL);
                langRow.setPadding(dp(14), dp(8), dp(14), dp(8));

                TextView langTitle = new TextView(activity);
                langTitle.setText(LocaleController.getString(exam != null && exam.isBilingual()
                        ? R.string.EveLaunchLanguageBilingual
                        : R.string.EveLaunchLanguage));
                langTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                langTitle.setTypeface(AndroidUtilities.bold());
                langTitle.setTextColor(textBlack);
                langRow.addView(langTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                TextView enChip = new TextView(activity);
                TextView hiChip = new TextView(activity);
                enChip.setText(LocaleController.getString(R.string.EveLaunchEnglish));
                hiChip.setText(LocaleController.getString(R.string.EveLaunchHindi));
                enChip.setGravity(Gravity.CENTER);
                hiChip.setGravity(Gravity.CENTER);
                enChip.setMinHeight(dp(38));
                hiChip.setMinHeight(dp(38));
                enChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                hiChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                enChip.setTypeface(AndroidUtilities.bold());
                hiChip.setTypeface(AndroidUtilities.bold());
                enChip.setPadding(dp(12), dp(8), dp(12), dp(8));
                hiChip.setPadding(dp(12), dp(8), dp(12), dp(8));

                Runnable syncLangChips = () -> {
                    boolean isHi = "hindi".equals(pickedLang[0]);
                    int activeFg = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
                    enChip.setBackground(Theme.createRoundRectDrawable(dp(10), isHi ? grayBg : accentBlue));
                    enChip.setTextColor(isHi ? textBlack : activeFg);
                    enChip.setSelected(!isHi);
                    enChip.setContentDescription("English" + (!isHi ? ", selected" : ""));
                    hiChip.setBackground(Theme.createRoundRectDrawable(dp(10), isHi ? accentBlue : grayBg));
                    hiChip.setTextColor(isHi ? activeFg : textBlack);
                    hiChip.setSelected(isHi);
                    hiChip.setContentDescription("Hindi" + (isHi ? ", selected" : ""));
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
                optsCard.addView(langRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }

            if (showLangRow && allowTutorMode) {
                View optDiv = new View(activity);
                optDiv.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams optDivLp = new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, hairlinePx);
                optDivLp.setMargins(dp(14), 0, dp(14), 0);
                optsCard.addView(optDiv, optDivLp);
            }

            if (allowTutorMode) {
                LinearLayout modeRow = new LinearLayout(activity);
                modeRow.setOrientation(LinearLayout.HORIZONTAL);
                modeRow.setGravity(Gravity.CENTER_VERTICAL);
                modeRow.setPadding(dp(14), dp(8), dp(14), dp(8));

                TextView modeTitle = new TextView(activity);
                modeTitle.setText(LocaleController.getString(R.string.EveLaunchMode));
                modeTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                modeTitle.setTypeface(AndroidUtilities.bold());
                modeTitle.setTextColor(textBlack);
                modeRow.addView(modeTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                TextView timedChip = new TextView(activity);
                TextView tutorChip = new TextView(activity);
                timedChip.setText(LocaleController.getString(R.string.EveLaunchModeTimed));
                tutorChip.setText(LocaleController.getString(R.string.EveLaunchModeTutor));
                timedChip.setGravity(Gravity.CENTER);
                tutorChip.setGravity(Gravity.CENTER);
                timedChip.setMinHeight(dp(38));
                tutorChip.setMinHeight(dp(38));
                timedChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                tutorChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                timedChip.setTypeface(AndroidUtilities.bold());
                tutorChip.setTypeface(AndroidUtilities.bold());
                timedChip.setPadding(dp(12), dp(8), dp(12), dp(8));
                tutorChip.setPadding(dp(12), dp(8), dp(12), dp(8));

                String tutorMsg = LocaleController.getString(R.string.EveLaunchTutorNote)
                        + (hasActiveSession ? ("\n" + LocaleController.getString(R.string.EveLaunchTutorActiveNote)) : "");
                tutorNoticeCell.setText(tutorMsg);

                Runnable syncModeChips = () -> {
                    boolean t = pickedTutor[0];
                    int activeFg = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
                    timedChip.setBackground(Theme.createRoundRectDrawable(dp(10), t ? grayBg : accentBlue));
                    timedChip.setTextColor(t ? textBlack : activeFg);
                    timedChip.setSelected(!t);
                    timedChip.setContentDescription("Timed Test" + (!t ? ", selected" : ""));
                    tutorChip.setBackground(Theme.createRoundRectDrawable(dp(10), t ? accentBlue : grayBg));
                    tutorChip.setTextColor(t ? activeFg : textBlack);
                    tutorChip.setSelected(t);
                    tutorChip.setContentDescription("Tutor Mode, non-ranked when assistance is used" + (t ? ", selected" : ""));
                    tutorNoticeCell.setVisibility(t ? View.VISIBLE : View.GONE);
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
                optsCard.addView(modeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }

            body.addView(optsCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 4));
            if (allowTutorMode) {
                body.addView(tutorNoticeCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        }

        // Actions card
        LinearLayout actionsCard = new LinearLayout(activity);
        actionsCard.setOrientation(LinearLayout.VERTICAL);
        actionsCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));

        BottomSheet sheet = new BottomSheet(activity, false, rp) {
            {
                shadowDrawable = new ColorDrawable(Color.TRANSPARENT);
            }
        };
        sheet.setCustomView(outer);
        sheet.setApplyTopPadding(false);
        sheet.setApplyBottomPadding(false);
        sheet.useBackgroundTopPadding = false;
        sheet.setBackgroundColorKey(Theme.key_windowBackgroundGray);
        sheet.fixNavigationBarKey(Theme.key_windowBackgroundGray);

        final boolean[] launching = new boolean[] { false };
        final String capturedUid = currentUid;
        BottomSheet.BottomSheetCell startCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        String primaryLabel = hasActiveSession
                ? LocaleController.getString(R.string.EveResumeTest).replace(" Test", "")
                : (pastAttempt != null
                        ? LocaleController.getString(R.string.EveLaunchRestart)
                        : LocaleController.getString(R.string.EveStartTest));
        startCell.setTextAndIcon(primaryLabel, R.drawable.ic_play);
        startCell.setTextColor(primaryColor);
        startCell.setIconColor(primaryColor);
        startCell.setContentDescription(primaryLabel + " " + spec.title);
        startCell.setOnClickListener(v -> {
            if (launching[0] || destroyed || !TextUtils.equals(capturedUid, currentUid)) {
                return;
            }
            launching[0] = true;
            sheet.dismiss();
            if (!hasActiveSession) {
                repo.clearLocalDraft(attemptKey);
            }
            EveAdminUiChrome.safePresentFragment(this, new EveTestPlayerFragment(exam, selected, "hindi".equals(pickedLang[0]), allowTutorMode && pickedTutor[0]));
        });
        actionsCard.addView(startCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        BottomSheet.BottomSheetCell offlineCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        int offlineIcon = isDownloadedNow ? R.drawable.msg_delete : R.drawable.msg_download;
        offlineCell.setTextAndIcon(spec.offlineActionLabel, offlineIcon);
        if (isDownloadingNow) {
            offlineCell.setEnabled(false);
            offlineCell.setAlpha(0.55f);
        } else {
            offlineCell.setOnClickListener(v -> {
                if (destroyed || !TextUtils.equals(capturedUid, currentUid)) return;
                sheet.dismiss();
                toggleOfflineDownload(selected, attemptKey);
            });
        }
        actionsCard.addView(offlineCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        if (exam == null || exam.enableLeaderboard) {
            BottomSheet.BottomSheetCell leaderboardCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
            leaderboardCell.setTextAndIcon(LocaleController.getString(R.string.EveLeaderboard), R.drawable.msg_stats);
            leaderboardCell.setOnClickListener(v -> {
                if (destroyed || !TextUtils.equals(capturedUid, currentUid)) return;
                sheet.dismiss();
                EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment(attemptKey, selected.getDisplayTitle()));
            });
            actionsCard.addView(leaderboardCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }

        BottomSheet.BottomSheetCell cancelCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        cancelCell.setTextAndIcon(LocaleController.getString(R.string.Cancel), R.drawable.msg_close);
        cancelCell.setTextColor(redColor);
        cancelCell.setIconColor(redColor);
        cancelCell.setOnClickListener(v -> sheet.dismiss());
        actionsCard.addView(cancelCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        body.addView(actionsCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 6, 16, 0));

        scrollView.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        outer.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 1f));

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
}
