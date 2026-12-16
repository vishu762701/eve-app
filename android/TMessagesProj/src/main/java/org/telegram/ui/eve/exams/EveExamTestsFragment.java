package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.Dialog;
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
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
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
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminExamDetailFragment;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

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

    public static final int TEST_FILTER_ALL = 0;
    public static final int TEST_FILTER_FULL = 1;
    public static final int TEST_FILTER_TOPIC = 2;
    public static final int TEST_FILTER_PYQ = 3;

    private static final int ID_RETRY = 200;
    private static final int BASE_TEST_ID = 100_000;

    private final EveExamModels.ExamSummary exam;
    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    @Nullable
    private SizeNotifierFrameLayout chatRoot;
    private SimpleActionBarMenuItem searchItem;
    private SimpleActionBarMenuItem adminAddItem;
    @Nullable
    private EveAdminUiChrome.PinnedTabs pinnedTabs;
    @Nullable
    private EveAdminUiChrome.AvatarHeaderHandle avatarHeader;
    private List<EveExamModels.GeneratedTestSummary> tests = Collections.emptyList();
    private final List<EveExamModels.GeneratedTestSummary> liveTests = new ArrayList<>();
    private final List<EveExamModels.GeneratedTestSummary> filteredTests = new ArrayList<>();
    private final List<TopicTestGroup> groupedTopicRows = new ArrayList<>();
    private final Map<String, EveExamModels.AttemptResult> latestAttemptsByKey = new HashMap<>();
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorMessage = "";
    private String searchQuery = "";
    private int testKindFilter = TEST_FILTER_ALL;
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
        if (group.parts.isEmpty()) return "";
        if (!group.isMultiPart()) {
            EveExamModels.GeneratedTestSummary only = group.parts.get(0);
            int qs = only.questionCount > 0 ? only.questionCount : (exam != null ? exam.questionCount : 20);
            int mins = only.timeLimitMinutes > 0 ? only.timeLimitMinutes : Math.max(10, Math.round(qs * 0.75f));
            String base = qs + " Qs \u2022 " + mins + " min \u2022 " + getTopicPartDifficultyLabel(1);
            if (attemptsByKey != null && exam != null) {
                EveExamModels.AttemptResult attempt = attemptsByKey.get(EveExamModels.buildAttemptKey(exam.id, only.id));
                if (attempt != null) {
                    int pct = attempt.total > 0
                            ? Math.max(0, (int) Math.round((attempt.score * 100.0) / attempt.total))
                            : Math.max(0, attempt.getAccuracyPercent());
                    return "\u2713 " + pct + "% \u2022 " + base;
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
        if (!test.isLive()) {
            int qCount = test.questionCount > 0 ? test.questionCount : (exam != null ? exam.questionCount : 0);
            String sub = qCount > 0 ? ("Draft • " + qCount + " Qs") : "Draft";
            return new SmartTestRowMeta(sub, "Draft", EveAdminUiChrome.AvatarRowCell.BADGE_RED);
        }
        if (test.availableFromMs > nowMs) {
            SimpleDateFormat fmt = new SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault());
            return new SmartTestRowMeta(
                    "Opens " + fmt.format(new Date(test.availableFromMs)),
                    "Scheduled",
                    EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL);
        }
        if (attempt != null) {
            String scoreStr = (attempt.score == Math.rint(attempt.score))
                    ? String.valueOf((long) attempt.score)
                    : String.format(Locale.US, "%.1f", attempt.score);
            int pct = attempt.total > 0
                    ? Math.max(0, (int) Math.round((attempt.score * 100.0) / attempt.total))
                    : Math.max(0, attempt.getAccuracyPercent());
            String sub = String.format(Locale.US, "\u2713 Scored %s/%d \u2022 %d%%", scoreStr, attempt.total, pct);
            return new SmartTestRowMeta(sub, "Retake", EveAdminUiChrome.AvatarRowCell.BADGE_GREEN);
        }
        String unattemptedSub = (test.questionCount > 0 && exam != null && exam.questionCount > 0
                && test.questionCount != exam.questionCount)
                ? (test.questionCount + " Qs")
                : "";
        return new SmartTestRowMeta(unattemptedSub, "Start Test", EveAdminUiChrome.AvatarRowCell.BADGE_BLUE);
    }

    private boolean isExamAdmin() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS);
    }

    public EveExamTestsFragment(EveExamModels.ExamSummary exam) {
        this.exam = exam;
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
                        }
                    }
                },
                () -> applyCleanTheme()
        );
        chrome = setupChrome;
        chrome.setClipListBelowHeader(true);
        listView = setupChrome.listView;
        chatRoot = setupChrome.rootView;
        pinnedTabs = EveAdminUiChrome.attachPinnedTabs(
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                new String[] { "Full Mocks (0)", "Topic-Wise (0)", "PYQ (0)" },
                0,
                page -> {
                    if (page == null) return;
                    int nextFilter = page == 2
                            ? TEST_FILTER_PYQ
                            : (page == 1 ? TEST_FILTER_TOPIC : TEST_FILTER_FULL);
                    if (testKindFilter != nextFilter) {
                        userPickedTab = true;
                        testKindFilter = nextFilter;
                        applyFilter(searchQuery);
                        if (listView != null) {
                            listView.scrollToPosition(0);
                        }
                    }
                }
        );
        if (pinnedTabs != null) {
            pinnedTabs.tabsContainer.setVisibility(View.VISIBLE);
            chrome.setExtraTopInsetPx(dp(EveAdminUiChrome.TABS_BAR_HEIGHT_DP));
        }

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
            moreItem.addSubItem(SUB_LEADERBOARD, R.drawable.msg_stats, LocaleController.getString(R.string.EveLeaderboard));
            moreItem.addSubItem(SUB_HISTORY, R.drawable.msg_recent, LocaleController.getString(R.string.EveResultHistory));
            moreItem.addSubItem(SUB_EXAM_INFO, R.drawable.msg_info, "Exam Info");
            if (exam != null && exam.hasSyllabus()) {
                moreItem.addSubItem(SUB_DOWNLOAD_SYLLABUS, R.drawable.msg_view_file, "Download Syllabus PDF");
            }
        }

        applyCleanTheme();

        hydrateAttemptHistory(EveExamRepository.getInstance().getCachedAttemptHistory());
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

    private void applyCleanTheme() {
        if (chatRoot == null && listView == null) {
            return;
        }
        int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider());
        if (chatRoot != null) {
            chatRoot.setBackgroundColor(bgColor);
        }
        if (listView != null) {
            listView.setBackgroundColor(bgColor);
        }
        if (avatarHeader != null) {
            avatarHeader.updateColors();
        }
        if (chrome != null) {
            chrome.syncHeaderBackdropAppearance();
        }
        if (pinnedTabs != null) {
            pinnedTabs.updateColors();
        }
        updateList();
    }

    @Override
    public void onResume() {
        super.onResume();
        applyCleanTheme();
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void loadAll() {
        hydrateAttemptHistory(EveExamRepository.getInstance().getCachedAttemptHistory());
        EveExamRepository.getInstance().loadAttemptHistory((list, err) -> {
            if (destroyed || list == null) return;
            hydrateAttemptHistory(list);
            updateList();
        });
        loadTests();
    }

    private void hydrateAttemptHistory(@Nullable List<EveExamModels.AttemptResult> history) {
        if (history == null) return;
        for (EveExamModels.AttemptResult item : history) {
            if (item == null || TextUtils.isEmpty(item.examId)) continue;
            EveExamModels.AttemptResult prev = latestAttemptsByKey.get(item.examId);
            if (prev == null || item.timestampMs >= prev.timestampMs) {
                latestAttemptsByKey.put(item.examId, item);
            }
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
        EveExamRepository.getInstance().loadTestsForExam(exam.id, (loaded, err) -> {
            if (destroyed) return;
            boolean hadNoTests = tests.isEmpty();
            loading = false;
            autoSync.markSynced();
            List<EveExamModels.GeneratedTestSummary> nextTests = loaded != null ? loaded : Collections.emptyList();
            String nextErr = err != null ? err : "";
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
        int fullCount = 0;
        int topicCount = 0;
        int pyqCount = 0;
        for (EveExamModels.GeneratedTestSummary t : liveTests) {
            if (t == null) continue;
            if (t.isPyq()) pyqCount++;
            else if (t.isTopicWise()) topicCount++;
            else fullCount++;
        }
        if (testKindFilter == TEST_FILTER_ALL || !userPickedTab) {
            if (fullCount > 0) {
                testKindFilter = TEST_FILTER_FULL;
            } else if (topicCount > 0) {
                testKindFilter = TEST_FILTER_TOPIC;
            } else if (pyqCount > 0) {
                testKindFilter = TEST_FILTER_PYQ;
            } else {
                testKindFilter = TEST_FILTER_FULL;
            }
        }

        if (pinnedTabs != null) {
            pinnedTabs.tabsContainer.setVisibility(View.VISIBLE);
            if (chrome != null) {
                chrome.setExtraTopInsetPx(dp(EveAdminUiChrome.TABS_BAR_HEIGHT_DP));
            }
            int selectedTab = testKindFilter == TEST_FILTER_PYQ
                    ? 2
                    : (testKindFilter == TEST_FILTER_TOPIC ? 1 : 0);
            pinnedTabs.setTabs(
                    new String[] {
                            "Full Mocks (" + fullCount + ")",
                            "Topic-Wise (" + topicCount + ")",
                            "PYQ (" + pyqCount + ")"
                    },
                    selectedTab);
        }

        filteredTests.clear();
        filteredTests.addAll(filterTestsByKindAndQuery(liveTests, testKindFilter, searchQuery));
        groupedTopicRows.clear();
        if (testKindFilter == TEST_FILTER_TOPIC) {
            groupedTopicRows.addAll(groupTopicTests(filteredTests, latestAttemptsByKey, exam != null ? exam.id : ""));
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
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (exam == null) {
            return;
        }
        items.add(UItem.asSpace(dp(2)));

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

        if (testKindFilter == TEST_FILTER_TOPIC) {
            if (groupedTopicRows.isEmpty()) {
                items.add(UItem.asShadow(
                        searchQuery.isEmpty()
                                ? "No topic-wise tests available yet."
                                : "No matching topic-wise tests found."));
                return;
            }
            for (int i = 0; i < groupedTopicRows.size(); i++) {
                TopicTestGroup group = groupedTopicRows.get(i);
                EveExamModels.GeneratedTestSummary first = group.parts.get(0);
                String rowSubtitle = buildTopicGroupSubtitle(group, exam, latestAttemptsByKey);
                String badge;
                int badgeStyle;
                if (group.isMultiPart()) {
                    badge = group.parts.size() + " Parts";
                    badgeStyle = group.doneCount >= group.parts.size()
                            ? EveAdminUiChrome.AvatarRowCell.BADGE_GREEN
                            : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
                } else {
                    EveExamModels.AttemptResult attempt = latestAttemptsByKey.get(EveExamModels.buildAttemptKey(exam.id, first.id));
                    badge = attempt != null ? "Retake" : "Start";
                    badgeStyle = attempt != null
                            ? EveAdminUiChrome.AvatarRowCell.BADGE_GREEN
                            : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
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

        if (filteredTests.isEmpty()) {
            String emptyText;
            if (!searchQuery.isEmpty()) {
                emptyText = "No matching " + getTestKindFilterLabel(testKindFilter).toLowerCase(Locale.US) + " tests found.";
            } else if (testKindFilter == TEST_FILTER_PYQ) {
                emptyText = "No PYQ papers available yet.";
            } else {
                emptyText = "No full mock tests available yet.";
            }
            items.add(UItem.asShadow(emptyText));
            return;
        }

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < filteredTests.size(); i++) {
            EveExamModels.GeneratedTestSummary test = filteredTests.get(i);
            String attemptKey = EveExamModels.buildAttemptKey(exam.id, test.id);
            EveExamModels.AttemptResult attempt = latestAttemptsByKey.get(attemptKey);
            SmartTestRowMeta meta = buildSmartTestRowMeta(test, exam, attempt, nowMs);
            String rowSubtitle = meta.subtitle;
            if (test.isTopicWise()) {
                String topicLabel = !test.topicTitle.isEmpty() ? ("Topic: " + test.topicTitle) : "Topic-Wise";
                rowSubtitle = rowSubtitle.isEmpty() ? topicLabel : (topicLabel + " \u2022 " + rowSubtitle);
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

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            loadTests();
            return;
        }
        int idx = item.id - BASE_TEST_ID;
        if (testKindFilter == TEST_FILTER_TOPIC) {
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
            EveExamModels.AttemptResult attempt = latestAttemptsByKey.get(aKey);
            String valueText;
            if (attempt != null) {
                int pct = attempt.total > 0
                        ? Math.max(0, (int) Math.round((attempt.score * 100.0) / attempt.total))
                        : Math.max(0, attempt.getAccuracyPercent());
                valueText = "\u2713 " + pct + "%";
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
        if (!isExamAdmin() || item == null || item.id < BASE_TEST_ID) {
            return false;
        }
        int idx = item.id - BASE_TEST_ID;
        EveExamModels.GeneratedTestSummary selected = null;
        if (testKindFilter == TEST_FILTER_TOPIC) {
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
        final boolean isLive = target.isLive();
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(
                isLive ? R.drawable.msg_archive : R.drawable.msg_folders,
                isLive ? "Move to Draft" : "Publish Live",
                () -> toggleTestStatus(target, isLive ? "paused" : "live"));
        options.add(
                R.drawable.msg_delete,
                "Delete Test",
                true,
                () -> confirmDeleteTest(target));
        options.show();
        return true;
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
        sb.append(LocaleController.getString(R.string.EveTimeLimit)).append(": ").append(exam.timeLimitMinutes).append(" min\n");
        sb.append(LocaleController.getString(R.string.EveQuestionsPerTest)).append(": ").append(exam.questionCount).append("\n");
        sb.append(LocaleController.getString(R.string.EveNegativeMarking)).append(": ").append(exam.negativeMarkingText).append("\n");
        sb.append("Live Mock Tests: ").append(liveTests.size());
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
        return getLaunchDialogActionOrder(false);
    }

    @NonNull
    public static List<String> getLaunchDialogActionOrder(boolean hasAttempt) {
        return java.util.Arrays.asList(hasAttempt ? "Retake Test" : "Start Test", "Leaderboard", "Cancel");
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
        String rawNeg = exam != null && !TextUtils.isEmpty(exam.negativeMarkingText)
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
        String attemptKey = EveExamModels.buildAttemptKey(exam != null ? exam.id : selected.examId, selected.id);
        String metadata = buildLaunchDialogMetadata(exam, selected);
        EveExamModels.AttemptResult pastAttempt = latestAttemptsByKey.get(attemptKey);

        SpannableStringBuilder messageBuilder = new SpannableStringBuilder(metadata);
        if (pastAttempt != null) {
            String scoreStr = (pastAttempt.score == Math.rint(pastAttempt.score))
                    ? String.valueOf((long) pastAttempt.score)
                    : String.format(Locale.US, "%.1f", pastAttempt.score);
            int pct = pastAttempt.total > 0
                    ? Math.max(0, (int) Math.round((pastAttempt.score * 100.0) / pastAttempt.total))
                    : Math.max(0, pastAttempt.getAccuracyPercent());
            String prevText = String.format(Locale.US, "\n\u2713 Best Score: %s/%d (%d%%)", scoreStr, pastAttempt.total, pct);
            int start = messageBuilder.length();
            messageBuilder.append(prevText);
            int end = messageBuilder.length();
            messageBuilder.setSpan(new ForegroundColorSpan(0xFF27B434), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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

        final EveExamRepository repo = EveExamRepository.getInstance();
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

        View divider = new View(activity);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        sheetContainer.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 0, 0, 4));

        BottomSheet sheet = new BottomSheet.Builder(activity, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(sheetContainer)
                .create();

        int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int redColor = Theme.getColor(Theme.key_text_RedRegular, rp);

        BottomSheet.BottomSheetCell startCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        startCell.setTextAndIcon(
                pastAttempt != null ? "Retake Test" : LocaleController.getString(R.string.EveStartTest),
                R.drawable.ic_play);
        startCell.setTextColor(accentBlue);
        startCell.setIconColor(accentBlue);
        startCell.setOnClickListener(v -> {
            sheet.dismiss();
            EveAdminUiChrome.safePresentFragment(this, new EveTestPlayerFragment(exam, selected, "hindi".equals(pickedLang[0])));
        });
        sheetContainer.addView(startCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        BottomSheet.BottomSheetCell leaderboardCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        leaderboardCell.setTextAndIcon(LocaleController.getString(R.string.EveLeaderboard), R.drawable.msg_stats);
        leaderboardCell.setOnClickListener(v -> {
            sheet.dismiss();
            EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment(attemptKey, selected.getDisplayTitle()));
        });
        sheetContainer.addView(leaderboardCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        BottomSheet.BottomSheetCell cancelCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        cancelCell.setTextAndIcon(LocaleController.getString(R.string.Cancel), R.drawable.msg_close);
        cancelCell.setTextColor(redColor);
        cancelCell.setIconColor(redColor);
        cancelCell.setOnClickListener(v -> sheet.dismiss());
        sheetContainer.addView(cancelCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        showDialog(sheet);
    }
}
