package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Telegram Settings-style 3-level Generated-Test Review Queue:
 * <ul>
 *     <li>Level 1 ({@link #MODE_STATUS_HUB}): 3-row status hub ({@code Pending}, {@code Approved}, {@code Rejected})
 *         with live counts and no top tab pills.</li>
 *     <li>Level 2 ({@link #MODE_EXAM_GROUPS}): exams that have tests in the selected review status,
 *         showing exam name/avatar and test count.</li>
 *     <li>Level 3 ({@link #MODE_EXAM_TESTS}): individual tests for the selected exam + review status,
 *         with search, sort, bulk approve/reject/delete, detail preview, and live parent refresh.</li>
 * </ul>
 */
public class EveAdminGeneratedTestsReviewFragment extends BaseFragment {

    public static final int STATUS_HUB = -1;
    public static final int TAB_PENDING = 0;
    public static final int TAB_APPROVED = 1;
    public static final int TAB_REJECTED = 2;

    public static final int MODE_STATUS_HUB = 0;
    public static final int MODE_EXAM_GROUPS = 1;
    public static final int MODE_EXAM_TESTS = 2;

    public static final int SORT_NEWEST = 0;
    public static final int SORT_OLDEST = 1;
    public static final int SORT_TEST_NUMBER = 2;
    public static final int SORT_MOST_QUESTIONS = 3;
    public static final int SORT_TITLE_AZ = 4;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 4;
    private static final int SUB_SORT = 20;
    private static final int SUB_APPROVE_ALL_CLEAN = 21;
    private static final int SUB_GEN_HISTORY = 22;

    private static final int ACTION_BULK_APPROVE = 10;
    private static final int ACTION_BULK_REJECT = 11;
    private static final int ACTION_BULK_DELETE = 12;

    static final int ID_RETRY = 101;
    static final int ID_APPROVE_ALL_CLEAN = 102;
    static final int ID_CAT_PENDING = 201;
    static final int ID_CAT_APPROVED = 202;
    static final int ID_CAT_REJECTED = 203;
    static final int BASE_EXAM_ID = 500;
    static final int BASE_TEST_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable private final String scopedExamId;
    @Nullable private final String scopedExamName;
    @Nullable private final Runnable onDataMutated;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private ActionBarMenuItem searchItem;
    @Nullable private ActionBarMenuSubItem sortSubItem;
    @Nullable private ActionBarMenuSubItem approveAllCleanSubItem;
    @Nullable private ActionBarMenuSubItem genHistorySubItem;

    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> allTests = Collections.emptyList();
    private final List<EveAdminModels.AdminGeneratedTestItem> pendingTests = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> approvedTests = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> rejectedTests = new ArrayList<>();
    private final List<EveAdminModels.FailedGenerationItem> failedEntries = new ArrayList<>();
    private final List<ExamGroup> visibleExamGroups = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> visibleTests = new ArrayList<>();
    private final List<EveAdminModels.FailedGenerationItem> visibleFailures = new ArrayList<>();
    private final Map<String, EveAdminModels.AdminExamItem> examMap = new HashMap<>();
    private final Set<String> selectedIds = new HashSet<>();

    private int activeTab;
    private int sortMode = SORT_NEWEST;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminGeneratedTestsReviewFragment() {
        this(STATUS_HUB, null, null, null);
    }

    public EveAdminGeneratedTestsReviewFragment(int initialTab) {
        this(normalizeStatus(initialTab), null, null, null);
    }

    public EveAdminGeneratedTestsReviewFragment(@Nullable String scopedExamId, @Nullable String scopedExamName) {
        this(TAB_PENDING, scopedExamId, scopedExamName, null);
    }

    public EveAdminGeneratedTestsReviewFragment(int initialTab, @Nullable String scopedExamId, @Nullable String scopedExamName) {
        this(normalizeStatus(initialTab), scopedExamId, scopedExamName, null);
    }

    private EveAdminGeneratedTestsReviewFragment(
            int statusFilter,
            @Nullable String scopedExamId,
            @Nullable String scopedExamName,
            @Nullable Runnable onDataMutated) {
        String cleanId = scopedExamId != null ? scopedExamId.trim() : "";
        String cleanName = scopedExamName != null ? scopedExamName.trim() : "";
        this.scopedExamId = cleanId.isEmpty() ? null : cleanId;
        this.scopedExamName = cleanName.isEmpty() ? null : cleanName;
        if (this.scopedExamId != null) {
            this.activeTab = statusFilter == STATUS_HUB ? TAB_PENDING : normalizeStatus(statusFilter);
        } else {
            this.activeTab = statusFilter;
        }
        this.onDataMutated = onDataMutated;
    }

    private static int normalizeStatus(int status) {
        if (status == TAB_PENDING || status == TAB_APPROVED || status == TAB_REJECTED) {
            return status;
        }
        return STATUS_HUB;
    }

    public int getViewMode() {
        if (scopedExamId != null) {
            return MODE_EXAM_TESTS;
        }
        if (activeTab == STATUS_HUB) {
            return MODE_STATUS_HUB;
        }
        return MODE_EXAM_GROUPS;
    }

    public boolean isHubMode() {
        return getViewMode() == MODE_STATUS_HUB;
    }

    public int getStatusFilter() {
        return activeTab;
    }

    @NonNull
    public static String getStatusShortLabel(int status) {
        if (status == TAB_APPROVED) return "Approved";
        if (status == TAB_REJECTED) return "Rejected";
        return "Pending";
    }

    @NonNull
    public static String getStatusTitle(int status) {
        if (status == TAB_PENDING) return "Pending Tests";
        if (status == TAB_APPROVED) return "Approved Tests";
        if (status == TAB_REJECTED) return "Rejected Tests";
        return "Test Review Queue";
    }

    @NonNull
    public static String getSortModeLabel(int mode) {
        switch (mode) {
            case SORT_OLDEST: return "Oldest First";
            case SORT_TEST_NUMBER: return "Test Number";
            case SORT_MOST_QUESTIONS: return "Most Questions";
            case SORT_TITLE_AZ: return "Title A\u2013Z";
            default: return "Newest First";
        }
    }

    @NonNull
    public static List<EveAdminModels.AdminGeneratedTestItem> filterTestsForExamScope(
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> tests,
            @Nullable String scopedExamId) {
        if (tests == null || tests.isEmpty()) {
            return Collections.emptyList();
        }
        String cleanScope = scopedExamId != null ? scopedExamId.trim() : "";
        List<EveAdminModels.AdminGeneratedTestItem> out = new ArrayList<>();
        for (EveAdminModels.AdminGeneratedTestItem t : tests) {
            if (t == null) continue;
            if (cleanScope.isEmpty() || cleanScope.equals(t.examId)) {
                out.add(t);
            }
        }
        return out;
    }

    @NonNull
    public static List<EveAdminModels.FailedGenerationItem> filterFailuresForExamScope(
            @Nullable List<EveAdminModels.FailedGenerationItem> failures,
            @Nullable String scopedExamId) {
        if (failures == null || failures.isEmpty()) {
            return Collections.emptyList();
        }
        String cleanScope = scopedExamId != null ? scopedExamId.trim() : "";
        List<EveAdminModels.FailedGenerationItem> out = new ArrayList<>();
        for (EveAdminModels.FailedGenerationItem f : failures) {
            if (f == null) continue;
            if (cleanScope.isEmpty() || cleanScope.equals(f.examId)) {
                out.add(f);
            }
        }
        return out;
    }

    @Nullable
    public String getScopedExamId() {
        return scopedExamId;
    }

    public static int classifyReviewTab(@NonNull EveAdminModels.AdminGeneratedTestItem test) {
        if (test.isRejected()) return TAB_REJECTED;
        if (test.isLive()) return TAB_APPROVED;
        return TAB_PENDING;
    }

    @NonNull
    public static String resolveReviewBadgeLabel(
            int tabIndex,
            @NonNull EveAdminModels.AdminGeneratedTestItem test) {
        if (tabIndex == TAB_APPROVED || test.isLive()) {
            return "Approved";
        }
        if (tabIndex == TAB_REJECTED || test.isRejected()) {
            return "Rejected";
        }
        return test.getValidationBadgeLabel();
    }

    public static int resolveReviewBadgeStyle(
            int tabIndex,
            @NonNull EveAdminModels.AdminGeneratedTestItem test) {
        String label = resolveReviewBadgeLabel(tabIndex, test);
        if ("Approved".equals(label) || "Clean".equals(label)) {
            return EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
        }
        if ("Duplicates".equals(label)) {
            return EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE;
        }
        return EveAdminUiChrome.AvatarRowCell.BADGE_RED;
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate();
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
        if (simpleActionBar != null && simpleActionBar.isActionModeShowed()) {
            if (invoked) clearMultiSelect();
            return false;
        }
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) simpleActionBar.closeSearchField();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        EveAdminRepository.ExamsCatalogData cached = repo.getCachedExamsCatalog();
        if (cached != null) {
            ingestData(cached, Collections.emptyList());
            loading = false;
        }

        final int mode = getViewMode();
        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                resolveHeaderTitle(),
                loading ? "Loading..." : buildHeaderSubtitle(),
                true,
                false,
                this::fillItems,
                this::onClick,
                mode == MODE_EXAM_TESTS ? this::onLongClick : null,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (simpleActionBar != null && simpleActionBar.isActionModeShowed()) {
                                clearMultiSelect();
                            } else {
                                finishFragment();
                            }
                        } else if (id == ACTION_BULK_APPROVE) {
                            confirmBulkStatus("live");
                        } else if (id == ACTION_BULK_REJECT) {
                            confirmBulkStatus("rejected");
                        } else if (id == ACTION_BULK_DELETE) {
                            confirmBulkDelete();
                        } else if (id == SUB_SORT) {
                            showSortDialog();
                        } else if (id == SUB_APPROVE_ALL_CLEAN) {
                            confirmApproveAllClean();
                        } else if (id == SUB_GEN_HISTORY) {
                            showGenerationHistoryDialog();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        searchItem = null;
        sortSubItem = null;
        approveAllCleanSubItem = null;
        genHistorySubItem = null;
        if (simpleActionBar != null && mode != MODE_STATUS_HUB) {
            if (mode == MODE_EXAM_TESTS) {
                SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
                actionMode.addItem(ACTION_BULK_APPROVE, R.drawable.ic_ab_done, getResourceProvider())
                        .setContentDescription("Approve Selected");
                actionMode.addItem(ACTION_BULK_REJECT, R.drawable.msg_block, getResourceProvider())
                        .setContentDescription("Reject Selected");
                actionMode.addItem(ACTION_BULK_DELETE, R.drawable.msg_delete, getResourceProvider())
                        .setContentDescription("Delete Selected");
            }

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            String searchHint = mode == MODE_EXAM_GROUPS
                    ? "Search exams"
                    : "Search test, number or provider";
            searchItem = EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, searchHint, getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.setContentDescription("More options");
            if (mode == MODE_EXAM_TESTS) {
                sortSubItem = moreItem.addSubItem(SUB_SORT, R.drawable.menu_sort_date, "Sort Tests");
            }
            approveAllCleanSubItem = moreItem.addSubItem(SUB_APPROVE_ALL_CLEAN, R.drawable.ic_ab_done, "Approve All Clean");
            genHistorySubItem = moreItem.addSubItem(SUB_GEN_HISTORY, R.drawable.msg_info, "Generation History");
        }

        applyFilter();
        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getViewMode() != MODE_EXAM_TESTS) {
            EveAdminRepository.ExamsCatalogData cached = repo.getCachedExamsCatalog();
            if (cached != null) {
                ingestData(cached, failedEntries);
                loading = false;
                applyFilter();
            }
        }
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

    private void notifyParentChanged() {
        if (onDataMutated != null) {
            onDataMutated.run();
        }
    }

    private void reloadAndNotify() {
        reload();
        notifyParentChanged();
    }

    private void openStatusGroup(int targetStatus) {
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveAdminGeneratedTestsReviewFragment(targetStatus, null, null, this::reload));
    }

    private void openExamTests(@NonNull ExamGroup group) {
        if (group.examId.trim().isEmpty()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "This test is not linked to an exam.").show();
            return;
        }
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveAdminGeneratedTestsReviewFragment(activeTab, group.examId, group.examName, this::reloadAndNotify));
    }

    private void ingestData(
            @Nullable EveAdminRepository.ExamsCatalogData catalog,
            @Nullable List<EveAdminModels.FailedGenerationItem> serverFailures) {
        exams = catalog != null && catalog.exams != null ? catalog.exams : Collections.emptyList();
        List<EveAdminModels.AdminGeneratedTestItem> rawTests =
                catalog != null && catalog.generatedTests != null ? catalog.generatedTests : Collections.emptyList();
        allTests = filterTestsForExamScope(rawTests, scopedExamId);

        examMap.clear();
        for (EveAdminModels.AdminExamItem ex : exams) {
            if (ex != null) examMap.put(ex.id, ex);
        }

        pendingTests.clear();
        approvedTests.clear();
        rejectedTests.clear();
        Set<String> validIds = new HashSet<>();
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t == null) continue;
            validIds.add(t.id);
            int tab = classifyReviewTab(t);
            if (tab == TAB_APPROVED) approvedTests.add(t);
            else if (tab == TAB_REJECTED) rejectedTests.add(t);
            else pendingTests.add(t);
        }
        if (!selectedIds.isEmpty()) {
            selectedIds.retainAll(validIds);
            EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        }

        List<EveAdminModels.FailedGenerationItem> mergedFailures = new ArrayList<>();
        Set<String> seenFailedExams = new HashSet<>();
        if (serverFailures != null) {
            for (EveAdminModels.FailedGenerationItem f : serverFailures) {
                if (f == null) continue;
                mergedFailures.add(f);
                seenFailedExams.add(f.examId);
            }
        }
        for (EveAdminModels.AdminExamItem ex : exams) {
            if (ex == null) continue;
            if (("failed".equalsIgnoreCase(ex.lastGenerationStatus) || !TextUtils.isEmpty(ex.lastGenerationError))
                    && !seenFailedExams.contains(ex.id)) {
                mergedFailures.add(new EveAdminModels.FailedGenerationItem(
                        ex.id,
                        ex.id,
                        ex.examName,
                        !TextUtils.isEmpty(ex.lastGenerationError) ? ex.lastGenerationError : "Generation failed",
                        "exam_status",
                        ex.questionCount,
                        ex.lastGenerationTimeMs));
            }
        }
        failedEntries.clear();
        failedEntries.addAll(filterFailuresForExamScope(mergedFailures, scopedExamId));
    }

    private void reload() {
        if (destroyed) return;
        loading = allTests.isEmpty() && failedEntries.isEmpty();
        errorText = "";
        if (loading) updateList();

        EveAdminRepository.ResultCallback<ReviewLoadBundle> cb =
                new EveAdminRepository.ResultCallback<ReviewLoadBundle>() {
                    @Override
                    public void onSuccess(ReviewLoadBundle data) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        if (data != null) {
                            ingestData(data.catalog, data.failures);
                        }
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load review queue.";
                        EveErrorReporter.reportAsyncFailure("EveAdminGeneratedTestsReviewFragment", "reload", errorText, httpStatus);
                        if (!allTests.isEmpty()) {
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this).createErrorBulletin(errorText).show();
                        }
                        applyFilter();
                    }
                };

        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData catalog) {
                repo.runWithAdminToken(cb, token -> {
                    List<EveAdminModels.FailedGenerationItem> failures = Collections.emptyList();
                    try {
                        failures = repo.fetchFailedGenerations(token);
                    } catch (Throwable ignored) {}
                    repo.postSuccess(cb, new ReviewLoadBundle(catalog, failures));
                });
            }

            @Override
            public void onError(String message, int httpStatus) {
                cb.onError(message, httpStatus);
            }
        });
    }

    private List<EveAdminModels.AdminGeneratedTestItem> getTestsForStatus(int status) {
        if (status == TAB_APPROVED) return approvedTests;
        if (status == TAB_REJECTED) return rejectedTests;
        return pendingTests;
    }

    @NonNull
    private String resolveHeaderTitle() {
        int mode = getViewMode();
        if (mode == MODE_EXAM_TESTS) {
            String raw = scopedExamName;
            if (TextUtils.isEmpty(raw) && scopedExamId != null) {
                EveAdminModels.AdminExamItem ex = examMap.get(scopedExamId);
                if (ex != null && !TextUtils.isEmpty(ex.examName)) {
                    raw = ex.examName;
                } else {
                    raw = scopedExamId;
                }
            }
            String plain = EveAnimatedEmojiHelper.stripMarkupToPlainText(raw != null ? raw : "Exam").trim();
            return plain.isEmpty() ? "Exam Tests" : plain;
        }
        return getStatusTitle(activeTab);
    }

    private String buildHeaderSubtitle() {
        int mode = getViewMode();
        if (loading && allTests.isEmpty() && failedEntries.isEmpty()) {
            return "Loading...";
        }
        if (!errorText.isEmpty() && allTests.isEmpty() && failedEntries.isEmpty()) {
            return "Unable to load";
        }
        if (mode == MODE_STATUS_HUB) {
            return pendingTests.size() + " pending \u2022 " + approvedTests.size() + " approved";
        }
        if (mode == MODE_EXAM_GROUPS) {
            int statusCount = getTestsForStatus(activeTab).size();
            return visibleExamGroups.size() + (visibleExamGroups.size() == 1 ? " exam" : " exams")
                    + " \u2022 " + statusCount + (statusCount == 1 ? " test" : " tests");
        }
        String sortTag = sortMode == SORT_NEWEST ? "" : (" \u2022 " + getSortModeLabel(sortMode));
        return visibleTests.size() + " " + getStatusShortLabel(activeTab) + sortTag;
    }

    private void applyFilter() {
        visibleExamGroups.clear();
        visibleTests.clear();
        visibleFailures.clear();

        int mode = getViewMode();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";

        if (mode == MODE_EXAM_GROUPS) {
            List<EveAdminModels.AdminGeneratedTestItem> src = getTestsForStatus(activeTab);
            LinkedHashMap<String, ExamGroup> grouped = new LinkedHashMap<>();
            for (EveAdminModels.AdminGeneratedTestItem t : src) {
                if (t == null) continue;
                String examId = t.examId != null ? t.examId.trim() : "";
                EveAdminModels.AdminExamItem ex = !examId.isEmpty() ? examMap.get(examId) : null;
                String examName = ex != null && !TextUtils.isEmpty(ex.examName)
                        ? ex.examName
                        : (!TextUtils.isEmpty(t.examName) ? t.examName : (!examId.isEmpty() ? examId : "Unassigned Exam"));
                String key = !examId.isEmpty() ? examId : ("name:" + examName.toLowerCase(Locale.US));
                ExamGroup group = grouped.get(key);
                if (group == null) {
                    String avatarUrl = ex != null && !TextUtils.isEmpty(ex.avatarUrl) ? ex.avatarUrl : t.avatarUrl;
                    String avatarEmoji = ex != null && !TextUtils.isEmpty(ex.avatarEmoji) ? ex.avatarEmoji : t.avatarEmoji;
                    int avatarColor = ex != null && ex.avatarColor >= 0 ? ex.avatarColor : t.avatarColor;
                    group = new ExamGroup(examId, examName, avatarUrl, avatarEmoji, avatarColor);
                    grouped.put(key, group);
                }
                group.testCount++;
                if (t.isCleanForApproval()) {
                    group.cleanCount++;
                }
                if (t.generatedAtMs > group.latestAtMs) {
                    group.latestAtMs = t.generatedAtMs;
                }
            }
            for (ExamGroup group : grouped.values()) {
                String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(group.examName).toLowerCase(Locale.US);
                if (q.isEmpty() || plainExam.contains(q) || group.examName.toLowerCase(Locale.US).contains(q)) {
                    visibleExamGroups.add(group);
                }
            }
            Collections.sort(visibleExamGroups, new Comparator<ExamGroup>() {
                @Override
                public int compare(ExamGroup a, ExamGroup b) {
                    int cmp = Integer.compare(b.testCount, a.testCount);
                    if (cmp != 0) return cmp;
                    String plainA = EveAnimatedEmojiHelper.stripMarkupToPlainText(a.examName);
                    String plainB = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.examName);
                    return plainA.compareToIgnoreCase(plainB);
                }
            });
        } else if (mode == MODE_EXAM_TESTS) {
            List<EveAdminModels.AdminGeneratedTestItem> src = getTestsForStatus(activeTab);
            for (EveAdminModels.AdminGeneratedTestItem t : src) {
                if (t == null) continue;
                String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.title).toLowerCase(Locale.US);
                String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.examName).toLowerCase(Locale.US);
                String prov = t.providerDisplayLabel().toLowerCase(Locale.US);
                if (q.isEmpty() || plainTitle.contains(q) || plainExam.contains(q)
                        || t.testNumber.toLowerCase(Locale.US).contains(q) || prov.contains(q)) {
                    visibleTests.add(t);
                }
            }
            sortVisibleTests(visibleTests, sortMode);
        }

        for (EveAdminModels.FailedGenerationItem f : failedEntries) {
            String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(f.examName).toLowerCase(Locale.US);
            if (q.isEmpty() || plainExam.contains(q) || f.errorMessage.toLowerCase(Locale.US).contains(q)) {
                visibleFailures.add(f);
            }
        }
        if (searchItem != null) {
            boolean hasAny = mode == MODE_EXAM_GROUPS
                    ? !getTestsForStatus(activeTab).isEmpty()
                    : !allTests.isEmpty();
            searchItem.setVisibility(hasAny ? View.VISIBLE : View.GONE);
        }
        syncOverflowLabels();
        EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, resolveHeaderTitle(), buildHeaderSubtitle());
        updateList();
    }

    private static void sortVisibleTests(List<EveAdminModels.AdminGeneratedTestItem> tests, int mode) {
        if (tests.size() < 2) return;
        Collections.sort(tests, new Comparator<EveAdminModels.AdminGeneratedTestItem>() {
            @Override
            public int compare(EveAdminModels.AdminGeneratedTestItem a, EveAdminModels.AdminGeneratedTestItem b) {
                if (mode == SORT_OLDEST) {
                    int cmp = Long.compare(a.generatedAtMs, b.generatedAtMs);
                    if (cmp != 0) return cmp;
                } else if (mode == SORT_TEST_NUMBER) {
                    int numA = parseLeadingNumber(a.testNumber);
                    int numB = parseLeadingNumber(b.testNumber);
                    int cmp = Integer.compare(numA, numB);
                    if (cmp != 0) return cmp;
                } else if (mode == SORT_MOST_QUESTIONS) {
                    int cmp = Integer.compare(b.questionCount, a.questionCount);
                    if (cmp != 0) return cmp;
                } else if (mode == SORT_TITLE_AZ) {
                    String titleA = EveAnimatedEmojiHelper.stripMarkupToPlainText(a.title);
                    String titleB = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title);
                    int cmp = titleA.compareToIgnoreCase(titleB);
                    if (cmp != 0) return cmp;
                } else {
                    int cmp = Long.compare(b.generatedAtMs, a.generatedAtMs);
                    if (cmp != 0) return cmp;
                }
                String plainA = EveAnimatedEmojiHelper.stripMarkupToPlainText(a.title);
                String plainB = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title);
                return plainA.compareToIgnoreCase(plainB);
            }
        });
    }

    private static int parseLeadingNumber(@Nullable String value) {
        if (value == null || value.isEmpty()) return Integer.MAX_VALUE;
        int i = 0;
        while (i < value.length() && !Character.isDigit(value.charAt(i))) {
            i++;
        }
        int start = i;
        while (i < value.length() && Character.isDigit(value.charAt(i))) {
            i++;
        }
        if (start == i) return Integer.MAX_VALUE;
        try {
            return Integer.parseInt(value.substring(start, i));
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome == null) return;

        int mode = getViewMode();
        if (mode == MODE_STATUS_HUB) {
            chrome.hideEmptyState();
            return;
        }
        if (!loading && allTests.isEmpty() && failedEntries.isEmpty() && !errorText.isEmpty()) {
            chrome.showEmptyState(
                    "Couldn't Load Review Queue",
                    errorText,
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    "Retry",
                    this::reload);
            return;
        }
        if (loading && allTests.isEmpty() && failedEntries.isEmpty()) {
            chrome.hideEmptyState();
            return;
        }

        boolean hasQuery = searchQuery != null && !searchQuery.trim().isEmpty();
        if (mode == MODE_EXAM_GROUPS && visibleExamGroups.isEmpty()) {
            String title;
            String sub;
            int stickerType = StickerEmptyView.STICKER_TYPE_NO_CONTACTS;
            if (hasQuery) {
                title = "No Matching Exams";
                sub = "No exams matched \"" + searchQuery.trim() + "\".";
                stickerType = StickerEmptyView.STICKER_TYPE_SEARCH;
            } else if (activeTab == TAB_PENDING) {
                title = "All Caught Up";
                sub = "No exams have tests waiting for review.";
            } else if (activeTab == TAB_APPROVED) {
                title = "No Approved Tests";
                sub = "No exams have approved live tests yet.";
            } else {
                title = "No Rejected Tests";
                sub = "No exams have rejected tests right now.";
            }
            chrome.showEmptyState(title, sub, stickerType, null, null);
            return;
        }
        if (mode == MODE_EXAM_TESTS && visibleTests.isEmpty()) {
            String title;
            String sub;
            int stickerType = StickerEmptyView.STICKER_TYPE_NO_CONTACTS;
            if (hasQuery) {
                title = "No Matching Tests";
                sub = "No tests matched \"" + searchQuery.trim() + "\".";
                stickerType = StickerEmptyView.STICKER_TYPE_SEARCH;
            } else if (activeTab == TAB_PENDING) {
                title = "All Caught Up";
                sub = "Nothing is waiting for review in this exam.";
            } else if (activeTab == TAB_APPROVED) {
                title = "No Approved Tests";
                sub = "No approved live tests for this exam yet.";
            } else {
                title = "No Rejected Tests";
                sub = "No rejected tests for this exam right now.";
            }
            chrome.showEmptyState(title, sub, stickerType, null, null);
            return;
        }
        chrome.hideEmptyState();
    }

    private void syncOverflowLabels() {
        int cleanCount = countCleanPendingTests();
        if (approveAllCleanSubItem != null) {
            boolean showClean = activeTab == TAB_PENDING && cleanCount > 0;
            approveAllCleanSubItem.setVisibility(showClean ? View.VISIBLE : View.GONE);
            approveAllCleanSubItem.setText("Approve All Clean (" + cleanCount + ")");
        }
        if (genHistorySubItem != null) {
            genHistorySubItem.setText("Generation History (" + failedEntries.size() + ")");
        }
        if (sortSubItem != null) {
            sortSubItem.setText("Sort: " + getSortModeLabel(sortMode));
        }
    }

    private int countCleanPendingTests() {
        int count = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : pendingTests) {
            if (t != null && t.isCleanForApproval()) count++;
        }
        return count;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        syncOverflowLabels();
        int mode = getViewMode();
        if (mode == MODE_STATUS_HUB) {
            fillStatusHubItems(items);
        } else if (mode == MODE_EXAM_GROUPS) {
            fillExamGroupsItems(items);
        } else {
            fillExamTestsItems(items);
        }
    }

    private void fillStatusHubItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Queue Sync",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        boolean showCounts = !(loading && allTests.isEmpty() && failedEntries.isEmpty());
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_PENDING,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.eve_ic_fluent_clock,
                "Pending",
                null,
                showCounts ? String.valueOf(pendingTests.size()) : null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_APPROVED,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.eve_ic_fluent_check_circle,
                "Approved",
                null,
                showCounts ? String.valueOf(approvedTests.size()) : null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_REJECTED,
                IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                R.drawable.eve_ic_fluent_dismiss_circle,
                "Rejected",
                null,
                showCounts ? String.valueOf(rejectedTests.size()) : null));
    }

    private void fillExamGroupsItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        if (!errorText.isEmpty() && !allTests.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Queue Sync",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && allTests.isEmpty() && failedEntries.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (visibleExamGroups.isEmpty()) {
            return;
        }

        int badgeStyle = activeTab == TAB_APPROVED
                ? EveAdminUiChrome.AvatarRowCell.BADGE_GREEN
                : (activeTab == TAB_REJECTED
                        ? EveAdminUiChrome.AvatarRowCell.BADGE_RED
                        : EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE);

        for (int i = 0; i < visibleExamGroups.size(); i++) {
            ExamGroup g = visibleExamGroups.get(i);
            String countLabel = g.testCount + (g.testCount == 1 ? " test" : " tests");
            String sub = (activeTab == TAB_PENDING && g.cleanCount > 0)
                    ? (countLabel + " \u2022 " + g.cleanCount + " clean")
                    : countLabel;
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_EXAM_ID + i,
                    g,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            !g.examId.isEmpty() ? g.examId : g.examName,
                            g.examName,
                            sub,
                            g.avatarUrl,
                            g.avatarEmoji,
                            g.avatarColor,
                            String.valueOf(g.testCount),
                            badgeStyle)));
        }
    }

    private void fillExamTestsItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        if (!errorText.isEmpty() && !allTests.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Queue Sync",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && allTests.isEmpty() && failedEntries.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (activeTab == TAB_PENDING) {
            int cleanPending = countCleanPendingTests();
            if (cleanPending > 0) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_APPROVE_ALL_CLEAN,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.eve_ic_fluent_check_circle,
                        "Approve All Clean (" + cleanPending + ")",
                        "Re-verifies zero errors before publishing",
                        "Approve"));
                items.add(UItem.asShadow(null));
            }
        }

        if (visibleTests.isEmpty()) {
            return;
        }

        for (int i = 0; i < visibleTests.size(); i++) {
            EveAdminModels.AdminGeneratedTestItem t = visibleTests.get(i);
            boolean selected = selectedIds.contains(t.id);
            String badge;
            int badgeStyle;
            String diffChip = selected ? "" : t.getDifficultyDisplayLabel();
            int diffStyle = EveAdminGeneratedTestsFragment.resolveDifficultyBadgeStyle(t.difficulty);
            if (selected) {
                badge = "\u2713 Selected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            } else {
                badge = resolveReviewBadgeLabel(activeTab, t);
                badgeStyle = resolveReviewBadgeStyle(activeTab, t);
            }

            String timeStr = t.generatedAtMs > 0L ? EveAdminUiChrome.formatDateTime(t.generatedAtMs) : "Recent";
            String numPart = !TextUtils.isEmpty(t.testNumber) ? (t.testNumber + " \u2022 ") : "";
            String sub = numPart + t.questionCount + " Qs \u2022 " + timeStr + " \u2022 " + t.providerDisplayLabel();

            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_TEST_ID + i,
                    t,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            t.id,
                            t.title,
                            sub,
                            t.avatarUrl,
                            t.avatarEmoji,
                            t.avatarColor,
                            badge,
                            badgeStyle,
                            diffChip,
                            diffStyle,
                            false,
                            false,
                            selected)));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        int mode = getViewMode();
        if (mode == MODE_STATUS_HUB) {
            if (item.id == ID_CAT_PENDING) {
                openStatusGroup(TAB_PENDING);
            } else if (item.id == ID_CAT_APPROVED) {
                openStatusGroup(TAB_APPROVED);
            } else if (item.id == ID_CAT_REJECTED) {
                openStatusGroup(TAB_REJECTED);
            }
            return;
        }
        if (mode == MODE_EXAM_GROUPS) {
            if (item.object instanceof ExamGroup) {
                openExamTests((ExamGroup) item.object);
            } else {
                int idx = item.id - BASE_EXAM_ID;
                if (idx >= 0 && idx < visibleExamGroups.size()) {
                    openExamTests(visibleExamGroups.get(idx));
                }
            }
            return;
        }
        if (item.id == ID_APPROVE_ALL_CLEAN) {
            confirmApproveAllClean();
            return;
        }
        int idx = item.id - BASE_TEST_ID;
        if (idx >= 0 && idx < visibleTests.size()) {
            EveAdminModels.AdminGeneratedTestItem t = visibleTests.get(idx);
            if (!selectedIds.isEmpty()) {
                EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, t.id);
                updateList();
            } else {
                EveAdminUiChrome.safePresentFragment(
                        this,
                        new EveAdminGeneratedTestDetailFragment(t, examMap.get(t.examId), this::reloadAndNotify));
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (getViewMode() != MODE_EXAM_TESTS || item == null) return false;
        int idx = item.id - BASE_TEST_ID;
        if (idx < 0 || idx >= visibleTests.size()) return false;
        EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, visibleTests.get(idx).id);
        updateList();
        return true;
    }

    private void clearMultiSelect() {
        selectedIds.clear();
        EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        updateList();
    }

    private void showSortDialog() {
        Activity act = getParentActivity();
        if (act == null) return;
        int[] modes = new int[]{SORT_NEWEST, SORT_OLDEST, SORT_TEST_NUMBER, SORT_MOST_QUESTIONS, SORT_TITLE_AZ};
        CharSequence[] labels = new CharSequence[modes.length];
        for (int i = 0; i < modes.length; i++) {
            labels[i] = (modes[i] == sortMode ? "\u2713 " : "") + getSortModeLabel(modes[i]);
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Sort Tests")
                .setItems(labels, (d, which) -> {
                    if (which >= 0 && which < modes.length && modes[which] != sortMode) {
                        sortMode = modes[which];
                        applyFilter();
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void confirmBulkStatus(String targetStatus) {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        boolean isLive = "live".equals(targetStatus);
        AlertDialog.Builder confirmBuilder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(isLive ? ("Approve " + ids.size() + " Tests?") : ("Reject " + ids.size() + " Tests?"))
                .setMessage(isLive
                        ? ("Move " + ids.size() + " selected test(s) LIVE immediately for students?")
                        : ("Mark " + ids.size() + " selected test(s) as Rejected?"))
                .setPositiveButton(isLive ? "Approve Live" : "Reject All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check,
                                            (isLive ? "Approved " : "Rejected ") + count + " test(s)").show();
                            reloadAndNotify();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk update failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.bulkUpdateGeneratedTestsStatus(token, ids, targetStatus)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (!isLive) {
            confirmBuilder.makeRed(AlertDialog.BUTTON_POSITIVE);
        }
        showDialog(confirmBuilder.create());
    }

    private void confirmBulkDelete() {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        AlertDialog.Builder confirmBuilder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Delete " + ids.size() + " Tests?")
                .setMessage("Permanently delete " + ids.size() + " selected generated test(s)?")
                .setPositiveButton("Delete", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<BulkDeleteResult> cb = new EveAdminRepository.ResultCallback<BulkDeleteResult>() {
                        @Override
                        public void onSuccess(BulkDeleteResult result) {
                            if (destroyed) return;
                            if (result.failedCount > 0) {
                                String msg = "Deleted " + result.deletedCount + ", failed " + result.failedCount
                                        + (result.firstError.isEmpty() ? "" : (": " + result.firstError));
                                BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this).createErrorBulletin(msg).show();
                            } else {
                                BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                        .createSimpleBulletin(R.raw.ic_delete, "Deleted " + result.deletedCount + " test(s)")
                                        .show();
                            }
                            reloadAndNotify();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createErrorBulletin(message != null ? message : "Delete failed.")
                                    .show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        int deleted = 0;
                        int failed = 0;
                        String firstError = "";
                        for (String id : ids) {
                            try {
                                repo.deleteGeneratedTest(token, id);
                                deleted++;
                            } catch (Throwable t) {
                                failed++;
                                if (firstError.isEmpty() && !TextUtils.isEmpty(t.getMessage())) {
                                    firstError = t.getMessage();
                                }
                            }
                        }
                        repo.postSuccess(cb, new BulkDeleteResult(deleted, failed, firstError));
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        confirmBuilder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(confirmBuilder.create());
    }

    private void confirmApproveAllClean() {
        Activity act = getParentActivity();
        if (act == null) return;
        final List<String> cleanIds = new ArrayList<>();
        for (EveAdminModels.AdminGeneratedTestItem t : pendingTests) {
            if (t != null && t.isCleanForApproval()) {
                cleanIds.add(t.id);
            }
        }
        if (cleanIds.isEmpty()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "No clean pending tests to approve.").show();
            return;
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Approve All Clean (" + cleanIds.size() + ")?")
                .setMessage("Publish " + cleanIds.size()
                        + " clean pending test(s) LIVE? The server re-verifies every test before publishing.")
                .setPositiveButton("Approve Clean", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Approved " + count + " clean test(s)")
                                    .show();
                            reloadAndNotify();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createErrorBulletin(message != null ? message : "Approve All Clean failed.")
                                    .show();
                        }
                    };
                    repo.runWithAdminToken(cb, token ->
                            repo.postSuccess(cb, repo.approveAllCleanGeneratedTests(token, scopedExamId, cleanIds)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void showGenerationHistoryDialog() {
        Activity act = getParentActivity();
        if (act == null) return;
        StringBuilder msg = new StringBuilder();
        if (failedEntries.isEmpty()) {
            msg.append("No failed generation events recorded.");
        } else {
            int maxShow = Math.min(20, failedEntries.size());
            for (int i = 0; i < maxShow; i++) {
                EveAdminModels.FailedGenerationItem f = failedEntries.get(i);
                if (i > 0) msg.append("\n\n");
                String timeText = f.timestampMs > 0L ? EveAdminUiChrome.formatDateTime(f.timestampMs) : "Recent";
                msg.append(i + 1).append(". ")
                        .append(EveAnimatedEmojiHelper.stripMarkupToPlainText(f.examName))
                        .append(" (").append(timeText).append(")\n")
                        .append(f.errorMessage);
            }
            if (failedEntries.size() > maxShow) {
                msg.append("\n\n...and ").append(failedEntries.size() - maxShow).append(" older entries.");
            }
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Generation History (Read-Only)")
                .setMessage(msg.toString())
                .setPositiveButton(LocaleController.getString(R.string.Close), null)
                .create());
    }

    static final class ExamGroup {
        final String examId;
        final String examName;
        final String avatarUrl;
        final String avatarEmoji;
        final int avatarColor;
        int testCount;
        int cleanCount;
        long latestAtMs;

        ExamGroup(String examId, String examName, String avatarUrl, String avatarEmoji, int avatarColor) {
            this.examId = examId != null ? examId : "";
            this.examName = examName != null ? examName : "Exam";
            this.avatarUrl = avatarUrl != null ? avatarUrl : "";
            this.avatarEmoji = avatarEmoji != null ? avatarEmoji : "";
            this.avatarColor = avatarColor;
        }
    }

    private static final class BulkDeleteResult {
        final int deletedCount;
        final int failedCount;
        final String firstError;

        BulkDeleteResult(int deletedCount, int failedCount, String firstError) {
            this.deletedCount = deletedCount;
            this.failedCount = failedCount;
            this.firstError = firstError != null ? firstError : "";
        }
    }

    private static final class ReviewLoadBundle {
        final EveAdminRepository.ExamsCatalogData catalog;
        final List<EveAdminModels.FailedGenerationItem> failures;

        ReviewLoadBundle(EveAdminRepository.ExamsCatalogData catalog, List<EveAdminModels.FailedGenerationItem> failures) {
            this.catalog = catalog;
            this.failures = failures;
        }
    }
}
