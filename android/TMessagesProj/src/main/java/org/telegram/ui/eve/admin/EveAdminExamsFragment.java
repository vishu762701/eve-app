package org.telegram.ui.eve.admin;

import android.content.Context;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamTestsFragment;
import org.telegram.ui.eve.exams.EvePdfHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Telegram Settings-style Exam Directory hub for EVE Admin Control Center.
 * Default constructor opens a 3-row category hub (Live, Hidden, Archived) with no top tab pills.
 * Tapping a category row opens a filtered {@link EveAdminExamsFragment} list with 0ms SWR cache,
 * parent-annotated sub-exams in Hidden & Archived, Smart Sort, Multi-Select Bulk Actions,
 * Clone, and drag-to-reorder in Live.
 */
public class EveAdminExamsFragment extends BaseFragment {

    public static final int CATEGORY_HUB = -1;
    public static final int TAB_LIVE = 0;
    public static final int TAB_HIDDEN = 1;
    public static final int TAB_ARCHIVED = 2;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_ADD = 3;
    private static final int MENU_MORE = 4;
    private static final int SUB_SORT = 41;
    private static final int SUB_REORDER = 42;
    private static final int SUB_MULTI_SELECT = 43;

    private static final int ACTION_BULK_LIVE = 51;
    private static final int ACTION_BULK_PAUSE = 52;
    private static final int ACTION_BULK_DRAFT = 53;
    private static final int ACTION_BULK_ARCHIVE = 54;

    public static final int SORT_MANUAL = 0;
    public static final int SORT_NEEDS_ATTENTION = 1;
    public static final int SORT_MOST_TESTS = 2;
    public static final int SORT_NAME_AZ = 3;

    private static final int ID_RETRY = 101;
    private static final int ID_CAT_LIVE = 201;
    private static final int ID_CAT_HIDDEN = 202;
    private static final int ID_CAT_ARCHIVED = 203;
    private static final int BASE_EXAM_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final int categoryFilter;
    @Nullable private final Runnable onCatalogChanged;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private ActionBarMenuItem searchItem;
    @Nullable private SimpleActionBarMenuItem addMenuItem;
    @Nullable private SimpleActionBarMenuItem moreMenuItem;
    @Nullable private org.telegram.ui.ActionBar.ActionBarMenuSubItem reorderSubItem;

    private boolean loading = true;
    private boolean destroyed = false;
    private boolean reorderMode = false;
    private boolean selectionMode = false;
    private int statusFilter;
    private int sortMode = SORT_MANUAL;
    private boolean forbidden = false;
    private String errorText = "";
    private String searchQuery = "";
    private final Set<String> selectedIds = new LinkedHashSet<>();

    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private final List<EveAdminModels.AdminExamItem> filteredExams = new ArrayList<>();
    private final Map<String, String> parentNameById = new HashMap<>();
    private List<EveAdminModels.AdminGeneratedTestItem> generatedTests = Collections.emptyList();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminExamsFragment() {
        this(CATEGORY_HUB, SORT_MANUAL, null);
    }

    public EveAdminExamsFragment(int categoryFilter) {
        this(categoryFilter, SORT_MANUAL, null);
    }

    private EveAdminExamsFragment(int categoryFilter, int initialSortMode, @Nullable Runnable onCatalogChanged) {
        if (categoryFilter == TAB_LIVE || categoryFilter == TAB_HIDDEN || categoryFilter == TAB_ARCHIVED) {
            this.categoryFilter = categoryFilter;
            this.statusFilter = categoryFilter;
        } else {
            this.categoryFilter = CATEGORY_HUB;
            this.statusFilter = TAB_LIVE;
        }
        if (initialSortMode >= SORT_MANUAL && initialSortMode <= SORT_NAME_AZ) {
            this.sortMode = initialSortMode;
        }
        this.onCatalogChanged = onCatalogChanged;
    }

    public boolean isHubMode() {
        return categoryFilter == CATEGORY_HUB;
    }

    private boolean isCategoryListMode() {
        return categoryFilter != CATEGORY_HUB;
    }

    @NonNull
    public static String getCategoryTitle(int categoryFilter) {
        if (categoryFilter == TAB_LIVE) return "Live Exams";
        if (categoryFilter == TAB_HIDDEN) return "Hidden Exams";
        if (categoryFilter == TAB_ARCHIVED) return "Archived Exams";
        return "Exams";
    }

    @NonNull
    public static String buildHiddenCategorySubtitle(int draftCount, int pausedCount) {
        if (draftCount > 0 && pausedCount > 0) {
            return draftCount + " draft \u2022 " + pausedCount + " paused";
        }
        if (draftCount > 0) {
            return draftCount + " draft";
        }
        if (pausedCount > 0) {
            return pausedCount + " paused";
        }
        return "Draft and paused exams";
    }

    public int getCategoryFilter() {
        return categoryFilter;
    }

    public static boolean canManageExamsCatalog(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS);
    }

    public static boolean canAccessFreshness(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

    public static boolean canAccessGeneratedTests(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
    }

    public static boolean canAccessTopics(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

    private boolean canManageExams() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS);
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
        if (selectionMode || (simpleActionBar != null && simpleActionBar.isActionModeShowed())) {
            if (invoked) clearMultiSelect();
            return false;
        }
        if (reorderMode) {
            if (invoked) toggleReorderMode(false);
            return false;
        }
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

        EveAdminRepository.ExamsCatalogData cachedCatalog = repo.getCachedExamsCatalog();
        if (cachedCatalog != null) {
            exams = cachedCatalog.exams;
            generatedTests = cachedCatalog.generatedTests;
            loading = false;
        } else {
            EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
            if (cached != null) {
                exams = cached.exams;
                generatedTests = cached.generatedTests;
                loading = exams.isEmpty();
            } else {
                loading = true;
            }
        }

        final boolean hubMode = isHubMode();
        statusFilter = hubMode ? TAB_LIVE : categoryFilter;
        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                getCategoryTitle(categoryFilter),
                null,
                hubMode,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (selectionMode || (simpleActionBar != null && simpleActionBar.isActionModeShowed())) {
                                clearMultiSelect();
                            } else if (reorderMode) {
                                toggleReorderMode(false);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_ADD) {
                            if (!canManageExams()) return;
                            if (reorderMode) {
                                toggleReorderMode(false);
                                return;
                            }
                            showAddExamChooser();
                        } else if (id == SUB_SORT) {
                            showSmartSortSheet();
                        } else if (id == SUB_REORDER) {
                            if (canManageExams()) toggleReorderMode(!reorderMode);
                        } else if (id == SUB_MULTI_SELECT) {
                            if (canManageExams()) startMultiSelectMode(null);
                        } else if (id == ACTION_BULK_LIVE) {
                            if (canManageExams()) applyBulkPublishMode("live");
                        } else if (id == ACTION_BULK_PAUSE) {
                            if (canManageExams()) applyBulkPublishMode("paused");
                        } else if (id == ACTION_BULK_DRAFT) {
                            if (canManageExams()) applyBulkPublishMode("draft");
                        } else if (id == ACTION_BULK_ARCHIVE) {
                            if (canManageExams()) applyBulkPublishMode("archived");
                        }
                    }
                },
                null
        );
        final boolean allowManageExams = canManageExams();
        listView = chrome.listView;
        if (!hubMode && allowManageExams && categoryFilter == TAB_LIVE) {
            listView.setReorderLongPressEnabled(true);
            listView.listenReorder(this::handleExamsReorder);
        }

        searchItem = null;
        moreMenuItem = null;
        reorderSubItem = null;
        addMenuItem = null;
        if (simpleActionBar != null) {
            if (!hubMode && allowManageExams) {
                SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
                actionMode.addItem(ACTION_BULK_LIVE, R.drawable.msg_select, getResourceProvider())
                        .setContentDescription("Publish Live");
                actionMode.addItem(ACTION_BULK_PAUSE, R.drawable.msg_block, getResourceProvider())
                        .setContentDescription("Pause");
                actionMode.addItem(ACTION_BULK_DRAFT, R.drawable.msg_edit, getResourceProvider())
                        .setContentDescription("Draft");
                actionMode.addItem(ACTION_BULK_ARCHIVE, R.drawable.msg_archive, getResourceProvider())
                        .setContentDescription("Archive");
            }

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            if (!hubMode) {
                searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                        .setIsSearchField(true)
                        .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                            @Override
                            public void onSearchExpand() {
                                if (reorderMode) toggleReorderMode(false);
                                searchQuery = "";
                                applyFilter();
                            }

                            @Override
                            public void onSearchCollapse() {
                                searchQuery = "";
                                applyFilter();
                            }

                            @Override
                            public void onTextChanged(EditText editText) {
                                searchQuery = editText.getText() != null ? editText.getText().toString() : "";
                                applyFilter();
                            }
                        });
                searchItem.setSearchFieldHint("Search exams or category");
            }
            if (allowManageExams) {
                addMenuItem = menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
            }
            moreMenuItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreMenuItem.setContentDescription("Directory Options");
            moreMenuItem.addSubItem(SUB_SORT, R.drawable.menu_sort_date, "Smart Sort");
            if (!hubMode && allowManageExams) {
                reorderSubItem = moreMenuItem.addSubItem(SUB_REORDER, R.drawable.msg_list, "Reorder Exams");
                moreMenuItem.addSubItem(SUB_MULTI_SELECT, R.drawable.msg_select, "Select Multiple");
            }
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
        if (isHubMode()) {
            EveAdminRepository.ExamsCatalogData cachedCatalog = repo.getCachedExamsCatalog();
            if (cachedCatalog != null) {
                exams = cachedCatalog.exams;
                generatedTests = cachedCatalog.generatedTests;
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
        if (chrome != null && chrome.rootView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) chrome.rootView).destroyEmojiFields();
        }
        super.onFragmentDestroy();
    }

    private void toggleReorderMode(boolean enable) {
        if (enable && (isHubMode() || !searchQuery.trim().isEmpty() || statusFilter != TAB_LIVE || sortMode != SORT_MANUAL || filteredExams.size() < 2)) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.info, "Clear search, open Live Exams & use Manual Order to reorder.").show();
            return;
        }
        if (enable && selectionMode) {
            clearMultiSelect();
        }
        reorderMode = enable;
        if (reorderSubItem != null) {
            reorderSubItem.setTextAndIcon(
                    reorderMode ? "Done Reordering" : "Reorder Exams",
                    reorderMode ? R.drawable.ic_ab_done : R.drawable.msg_list);
        }
        if (listView != null) {
            listView.allowReorder(reorderMode);
        }
        applyFilter();
    }

    public void reload() {
        if (destroyed) return;
        loading = exams.isEmpty() && repo.getCachedExamsCatalog() == null;
        forbidden = false;
        errorText = "";
        if (loading) {
            updateList();
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed) return;
                loading = false;
                forbidden = false;
                autoSync.markSynced();
                if (data != null) {
                    exams = data.exams;
                    generatedTests = data.generatedTests;
                }
                applyFilter();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loading = false;
                forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                autoSync.markSynced();
                errorText = message != null ? message : "Failed to load exams.";
                EveErrorReporter.reportAsyncFailure("EveAdminExamsFragment", "loadExamsCatalog", errorText, httpStatus);
                if (!exams.isEmpty()) {
                    BulletinFactory.of(EveAdminExamsFragment.this).createErrorBulletin(errorText).show();
                }
                updateList();
            }
        });
    }

    public static boolean matchesStatusFilter(@NonNull EveAdminModels.AdminExamItem exam, int filter) {
        if (filter == TAB_LIVE) {
            return !exam.isPaused() && !exam.isDraft() && !exam.isArchived();
        }
        if (filter == TAB_HIDDEN) {
            return exam.isDraft() || exam.isPaused();
        }
        if (filter == TAB_ARCHIVED) {
            return exam.isArchived();
        }
        return true;
    }

    public static boolean shouldIncludeExamInDirectory(
            @NonNull EveAdminModels.AdminExamItem exam,
            int filter,
            @Nullable String query) {
        if (!matchesStatusFilter(exam, filter)) {
            return false;
        }
        boolean hasQuery = query != null && !query.trim().isEmpty();
        if (hasQuery || filter == TAB_HIDDEN || filter == TAB_ARCHIVED) {
            return true;
        }
        return exam.parentExamId.trim().isEmpty();
    }

    private void notifyCatalogChanged() {
        if (onCatalogChanged != null) {
            onCatalogChanged.run();
        }
    }

    private void reloadAndNotify() {
        reload();
        notifyCatalogChanged();
    }

    private void openCategory(int tabFilter) {
        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamsFragment(tabFilter, sortMode, this::reload));
    }

    private void applyFilter() {
        filteredExams.clear();
        parentNameById.clear();
        if (isHubMode()) {
            if (moreMenuItem != null) {
                moreMenuItem.setVisibility(View.VISIBLE);
            }
            if (simpleActionBar != null) {
                if (exams.isEmpty()) {
                    simpleActionBar.setSubtitle(null);
                } else {
                    int totalShown = countHubCategoryTotal();
                    int displayTotal = totalShown > 0 ? totalShown : exams.size();
                    String sortTag = sortMode == SORT_MANUAL ? "" : (" \u2022 " + getSortModeLabel(sortMode));
                    simpleActionBar.setSubtitle(displayTotal + (displayTotal == 1 ? " exam" : " exams") + sortTag);
                }
            }
            updateList();
            return;
        }
        for (EveAdminModels.AdminExamItem exam : exams) {
            if (exam == null || exam.id.trim().isEmpty()) continue;
            String plain = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).trim();
            if (!plain.isEmpty()) {
                parentNameById.put(exam.id.trim(), plain);
            }
        }
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminExamItem exam : exams) {
            if (exam == null || !shouldIncludeExamInDirectory(exam, statusFilter, q)) continue;
            if (q.isEmpty()) {
                filteredExams.add(exam);
            } else {
                String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).toLowerCase(Locale.US);
                String parentId = exam.parentExamId.trim();
                String parentName = !parentId.isEmpty() ? parentNameById.get(parentId) : null;
                if (plainName.contains(q)
                        || exam.examName.toLowerCase(Locale.US).contains(q)
                        || exam.category.toLowerCase(Locale.US).contains(q)
                        || (parentName != null && parentName.toLowerCase(Locale.US).contains(q))) {
                    filteredExams.add(exam);
                }
            }
        }
        Map<String, Integer> subCounts = new HashMap<>();
        Map<String, Integer> testCounts = new HashMap<>();
        for (EveAdminModels.AdminExamItem ex : filteredExams) {
            if (ex == null) continue;
            int subCnt = ex.parentExamId.trim().isEmpty()
                    ? (ex.subExamCount > 0 ? ex.subExamCount : countSubExams(ex.id))
                    : 0;
            int testCnt = ex.liveTestCount >= 0 ? ex.liveTestCount : Math.max(0, ex.totalTestCount);
            subCounts.put(ex.id, subCnt);
            testCounts.put(ex.id, testCnt);
        }
        sortExams(filteredExams, sortMode, testCounts, subCounts);

        if (searchItem != null) {
            searchItem.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (moreMenuItem != null) {
            moreMenuItem.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (reorderSubItem != null) {
            boolean canReorder = q.isEmpty() && statusFilter == TAB_LIVE && sortMode == SORT_MANUAL && filteredExams.size() > 1;
            reorderSubItem.setVisibility(canReorder || reorderMode ? View.VISIBLE : View.GONE);
        }
        if (simpleActionBar != null) {
            if (reorderMode) {
                simpleActionBar.setSubtitle("Hold & drag exams to reorder Home order");
            } else if (loading && exams.isEmpty()) {
                simpleActionBar.setSubtitle(null);
            } else {
                String sortTag = sortMode == SORT_MANUAL ? "" : (" \u2022 " + getSortModeLabel(sortMode));
                String countLabel = q.isEmpty()
                        ? (filteredExams.size() + (filteredExams.size() == 1 ? " exam" : " exams"))
                        : (filteredExams.size() + " matching");
                simpleActionBar.setSubtitle(countLabel + sortTag);
            }
        }
        updateList();
    }

    private int countHubCategoryTotal() {
        int total = 0;
        for (EveAdminModels.AdminExamItem exam : exams) {
            if (exam == null) continue;
            if (shouldIncludeExamInDirectory(exam, TAB_LIVE, "")
                    || shouldIncludeExamInDirectory(exam, TAB_HIDDEN, "")
                    || shouldIncludeExamInDirectory(exam, TAB_ARCHIVED, "")) {
                total++;
            }
        }
        return total;
    }

    public static String getSortModeLabel(int sortMode) {
        switch (sortMode) {
            case SORT_NEEDS_ATTENTION: return "Needs Attention";
            case SORT_MOST_TESTS: return "Most Tests";
            case SORT_NAME_AZ: return "Name A\u2013Z";
            default: return "Manual Order";
        }
    }

    public static void sortExams(
            @NonNull List<EveAdminModels.AdminExamItem> list,
            int sortMode,
            @NonNull Map<String, Integer> testCounts,
            @NonNull Map<String, Integer> subCounts) {
        if (list.size() < 2 || sortMode == SORT_MANUAL) {
            return;
        }
        Collections.sort(list, new Comparator<EveAdminModels.AdminExamItem>() {
            @Override
            public int compare(EveAdminModels.AdminExamItem a, EveAdminModels.AdminExamItem b) {
                if (sortMode == SORT_NEEDS_ATTENTION) {
                    int scoreA = computeAttentionScore(a, valOrZero(testCounts.get(a.id)), valOrZero(subCounts.get(a.id)));
                    int scoreB = computeAttentionScore(b, valOrZero(testCounts.get(b.id)), valOrZero(subCounts.get(b.id)));
                    int cmp = Integer.compare(scoreB, scoreA);
                    if (cmp != 0) return cmp;
                    int tCmp = Integer.compare(valOrZero(testCounts.get(a.id)), valOrZero(testCounts.get(b.id)));
                    if (tCmp != 0) return tCmp;
                } else if (sortMode == SORT_MOST_TESTS) {
                    int cmp = Integer.compare(valOrZero(testCounts.get(b.id)), valOrZero(testCounts.get(a.id)));
                    if (cmp != 0) return cmp;
                }
                String nameA = EveAnimatedEmojiHelper.stripMarkupToPlainText(a.examName);
                String nameB = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.examName);
                return nameA.compareToIgnoreCase(nameB);
            }
        });
    }

    private static int valOrZero(@Nullable Integer v) {
        return v != null ? v : 0;
    }

    public static int computeAttentionScore(@NonNull EveAdminModels.AdminExamItem exam, int testCount, int subCount) {
        int score = 0;
        if (exam.questionCount <= 0 || exam.timeLimitMinutes <= 0) {
            score += 3;
        }
        if (exam.markingRules != null && exam.markingRules.totalMarks <= 0.0) {
            score += 2;
        }
        if (exam.sections != null && !exam.sections.isEmpty()) {
            int secSum = 0;
            for (EveAdminModels.ExamSectionItem s : exam.sections) {
                if (s != null) {
                    secSum += Math.max(0, s.questionCount);
                }
            }
            if (secSum != exam.questionCount) {
                score += 3;
            }
        }
        if (subCount > 0) {
            if (testCount == 0) {
                score += 1;
            }
            return score;
        }
        boolean hasSyllabus = EvePdfHelper.isValidStoredSyllabusPdfRef(exam.syllabusUrl);
        if (!hasSyllabus) score += 2;
        if (testCount == 0) score += 2;
        return score;
    }

    @NonNull
    public static String buildExamRowSubtitle(
            @NonNull EveAdminModels.AdminExamItem exam,
            int subCount,
            int testCount) {
        return buildExamRowSubtitle(exam, subCount, testCount, -1);
    }

    @NonNull
    public static String buildExamRowSubtitle(
            @NonNull EveAdminModels.AdminExamItem exam,
            int subCount,
            int testCount,
            int topicCount) {
        return buildExamRowSubtitle(exam, subCount, testCount, topicCount, null);
    }

    @NonNull
    public static String buildExamRowSubtitle(
            @NonNull EveAdminModels.AdminExamItem exam,
            int subCount,
            int testCount,
            int topicCount,
            @Nullable String parentName) {
        if (subCount > 0) {
            return subCount + (subCount == 1 ? " sub-exam" : " sub-exams")
                    + " \u2022 " + testCount + (testCount == 1 ? " test" : " tests");
        }
        StringBuilder sub = new StringBuilder();
        if (!exam.parentExamId.trim().isEmpty()) {
            String cleanParent = parentName != null ? parentName.trim() : "";
            if (!cleanParent.isEmpty()) {
                sub.append("Under ").append(cleanParent).append(" \u2022 ");
            } else {
                sub.append("Sub-exam \u2022 ");
            }
        }
        sub.append(testCount).append(testCount == 1 ? " test" : " tests");
        if (topicCount >= 0) {
            sub.append(" \u2022 ").append(topicCount).append(topicCount == 1 ? " topic" : " topics");
        } else {
            boolean hasSyllabus = EvePdfHelper.isValidStoredSyllabusPdfRef(exam.syllabusUrl);
            sub.append(hasSyllabus ? " \u2022 Syllabus \u2713" : " \u2022 No Syllabus");
        }
        return sub.toString();
    }

    private int countSubExams(String parentId) {
        int count = 0;
        for (EveAdminModels.AdminExamItem e : exams) {
            if (parentId.equals(e.parentExamId.trim())) {
                count++;
            }
        }
        return count;
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome == null) {
            return;
        }
        if (isHubMode()) {
            chrome.hideEmptyState();
            return;
        }
        if (!loading && exams.isEmpty() && !errorText.isEmpty()) {
            chrome.showEmptyState(
                    forbidden ? "Permission Required" : "Couldn't Load Exams",
                    forbidden ? "Your admin role does not include permission to view the exam catalog." : errorText,
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    "Retry",
                    this::reload);
        } else if (!loading && exams.isEmpty()) {
            chrome.showEmptyState(
                    "No Exams Yet",
                    canManageExams()
                            ? "Tap + in the top bar to create your first exam."
                            : "No exams available in catalog.",
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    null,
                    null);
        } else if (!loading && filteredExams.isEmpty()) {
            chrome.showEmptyState(
                    "No Exams Matched",
                    searchQuery.trim().isEmpty()
                            ? "No exams in this status."
                            : "No exams matched \"" + searchQuery.trim() + "\".",
                    StickerEmptyView.STICKER_TYPE_SEARCH,
                    null,
                    null);
        } else {
            chrome.hideEmptyState();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (isHubMode()) {
            fillHubItems(items);
        } else {
            fillExamListItems(items, adapter);
        }
    }

    private void fillHubItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);
        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Exams",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        boolean showCounts = !(loading && exams.isEmpty());
        int liveCount = 0;
        int liveSubCount = 0;
        int hiddenCount = 0;
        int draftCount = 0;
        int pausedCount = 0;
        int archivedCount = 0;
        for (EveAdminModels.AdminExamItem exam : exams) {
            if (exam == null) continue;
            if (shouldIncludeExamInDirectory(exam, TAB_LIVE, "")) {
                liveCount++;
            } else if (matchesStatusFilter(exam, TAB_LIVE) && !exam.parentExamId.trim().isEmpty()) {
                liveSubCount++;
            } else if (shouldIncludeExamInDirectory(exam, TAB_HIDDEN, "")) {
                hiddenCount++;
                if (exam.isPaused()) {
                    pausedCount++;
                } else if (exam.isDraft()) {
                    draftCount++;
                }
            } else if (shouldIncludeExamInDirectory(exam, TAB_ARCHIVED, "")) {
                archivedCount++;
            }
        }

        String liveSubtitle = (showCounts && liveSubCount > 0)
                ? ("Visible to students \u2022 " + liveSubCount + (liveSubCount == 1 ? " sub-exam" : " sub-exams"))
                : "Published exams visible to students";

        items.add(UItem.asHeader("Exam Status"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_LIVE,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.eve_ic_fluent_check_circle,
                "Live",
                liveSubtitle,
                showCounts ? String.valueOf(liveCount) : null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_HIDDEN,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.eve_ic_fluent_eye_off,
                "Hidden",
                showCounts ? buildHiddenCategorySubtitle(draftCount, pausedCount) : "Draft and paused exams",
                showCounts ? String.valueOf(hiddenCount) : null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_ARCHIVED,
                IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                R.drawable.eve_ic_fluent_archive,
                "Archived",
                "Archived exams hidden from students",
                showCounts ? String.valueOf(archivedCount) : null));
        items.add(UItem.asShadow(
                exams.isEmpty() && !loading && errorText.isEmpty()
                        ? (canManageExams()
                                ? "No exams yet. Tap + in the top bar to create your first exam."
                                : "No exams available in catalog.")
                        : "Tap a category to view and manage its exams."));
    }

    private void fillExamListItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);
        if (!errorText.isEmpty() && !exams.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Exams",
                    errorText,
                    "Retry"));
        }

        if (loading && exams.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredExams.isEmpty()) {
            return;
        }

        boolean tabReorder = reorderMode && isCategoryListMode() && statusFilter == TAB_LIVE && adapter != null;
        if (tabReorder) {
            adapter.reorderSectionStart();
        }
        for (int i = 0; i < filteredExams.size(); i++) {
            EveAdminModels.AdminExamItem exam = filteredExams.get(i);
            String statusLabel;
            int badgeStyle;
            if (exam.isArchived()) {
                statusLabel = "Archived";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
            } else if (exam.isPaused()) {
                statusLabel = "Paused";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else if (exam.isDraft()) {
                statusLabel = "Draft";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE;
            } else {
                statusLabel = "Live";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
            }
            int subCount = exam.parentExamId.trim().isEmpty()
                    ? (exam.subExamCount > 0 ? exam.subExamCount : countSubExams(exam.id))
                    : 0;
            int testCount = exam.liveTestCount >= 0 ? exam.liveTestCount : Math.max(0, exam.totalTestCount);
            int topicCount = subCount > 0 ? -1 : (exam.topicCount >= 0 ? exam.topicCount : repo.exams.getCachedTopicCount(exam.id));
            boolean isSelected = selectionMode && selectedIds.contains(exam.id);
            if (isSelected) {
                statusLabel = "\u2713 Selected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            }
            String parentId = exam.parentExamId.trim();
            String parentName = !parentId.isEmpty() ? parentNameById.get(parentId) : null;
            String subText = buildExamRowSubtitle(exam, subCount, testCount, topicCount, parentName);
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_EXAM_ID + i,
                    exam,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            exam.id,
                            exam.examName,
                            subText,
                            exam.avatarUrl,
                            exam.avatarEmoji,
                            exam.avatarColor,
                            statusLabel,
                            badgeStyle)));
        }
        if (tabReorder) {
            adapter.reorderSectionEnd();
        }
    }

    private void handleExamsReorder(int sectionId, ArrayList<UItem> reorderedItems) {
        if (destroyed || !reorderMode || reorderedItems == null || reorderedItems.size() < 2) return;
        final List<EveAdminModels.AdminExamItem> prevExams = new ArrayList<>(exams);
        List<EveAdminModels.AdminExamItem> nextTop = new ArrayList<>(reorderedItems.size());
        List<String> orderedIds = new ArrayList<>(reorderedItems.size());
        for (UItem u : reorderedItems) {
            if (u != null && u.object instanceof EveAdminModels.AdminExamItem) {
                EveAdminModels.AdminExamItem ex = (EveAdminModels.AdminExamItem) u.object;
                nextTop.add(ex);
                orderedIds.add(ex.id);
            }
        }
        if (orderedIds.isEmpty()) return;

        Set<String> reorderedIdSet = new LinkedHashSet<>(orderedIds);
        List<EveAdminModels.AdminExamItem> merged = new ArrayList<>(nextTop);
        for (EveAdminModels.AdminExamItem e : prevExams) {
            if (e == null || reorderedIdSet.contains(e.id)) continue;
            merged.add(e);
            if (e.parentExamId.trim().isEmpty()) {
                orderedIds.add(e.id);
            }
        }
        exams = merged;
        filteredExams.clear();
        filteredExams.addAll(nextTop);

        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                notifyCatalogChanged();
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Exam order saved").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                exams = prevExams;
                applyFilter();
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createErrorBulletin(message != null ? message : "Could not save exam order.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.reorderExams(token, orderedIds);
            repo.postSuccess(cb, null);
        });
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || reorderMode) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_CAT_LIVE) {
            openCategory(TAB_LIVE);
        } else if (item.id == ID_CAT_HIDDEN) {
            openCategory(TAB_HIDDEN);
        } else if (item.id == ID_CAT_ARCHIVED) {
            openCategory(TAB_ARCHIVED);
        } else if (item.id >= BASE_EXAM_ID) {
            int idx = item.id - BASE_EXAM_ID;
            if (idx >= 0 && idx < filteredExams.size()) {
                EveAdminModels.AdminExamItem exam = filteredExams.get(idx);
                if (selectionMode) {
                    boolean active = EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, exam.id);
                    if (!active) {
                        selectionMode = false;
                    }
                    updateList();
                    return;
                }
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(exam, generatedTests, this::reloadAndNotify));
            }
        }
    }

    @NonNull
    public static List<String> getValidLongPressStatusActions(@NonNull EveAdminModels.AdminExamItem exam) {
        List<String> actions = new ArrayList<>(3);
        boolean isLiveOrInherit = !exam.isPaused() && !exam.isDraft() && !exam.isArchived();
        if (!isLiveOrInherit) {
            actions.add("live");
        }
        if (!exam.isPaused()) {
            actions.add("paused");
        }
        if (!exam.isDraft()) {
            actions.add("draft");
        }
        if (!exam.isArchived()) {
            actions.add("archived");
        }
        return actions;
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (reorderMode || item == null || item.id < BASE_EXAM_ID || view == null) {
            return false;
        }
        int idx = item.id - BASE_EXAM_ID;
        if (idx < 0 || idx >= filteredExams.size()) {
            return false;
        }
        EveAdminModels.AdminExamItem exam = filteredExams.get(idx);
        if (selectionMode) {
            boolean active = EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, exam.id);
            if (!active) {
                selectionMode = false;
            }
            updateList();
            return true;
        }
        boolean allowManageExams = canManageExams();
        ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, view, allowManageExams), listView, view, getResourceProvider());
        if (allowManageExams) {
            options.add(R.drawable.msg_edit, "Edit", () ->
                    EveAdminUiChrome.safePresentFragment(this, EveAdminExamEditorFragment.forEditExam(exam, this::reloadAndNotify)));
            if (exam.parentExamId.trim().isEmpty()) {
                options.add(R.drawable.msg_add, "Add Sub-Exam", () ->
                        EveAdminUiChrome.safePresentFragment(this, EveAdminExamEditorFragment.forCreateSubExam(exam, this::reloadAndNotify)));
            }
            options.add(R.drawable.msg_copy, "Clone", () ->
                    EveAdminUiChrome.safePresentFragment(this, EveAdminExamEditorFragment.forCloneExam(exam, this::reloadAndNotify)));
            ItemOptions statusSub = options.makeSwipeback();
            statusSub.add(R.drawable.ic_ab_back, "Back", options::closeSwipeback);
            statusSub.addGap();
            for (String targetMode : getValidLongPressStatusActions(exam)) {
                if ("live".equals(targetMode)) {
                    statusSub.add(R.drawable.msg_select, "Make Live", () -> {
                        options.dismiss();
                        quickToggleExamPublish(exam, "live");
                    });
                } else if ("paused".equals(targetMode)) {
                    statusSub.add(R.drawable.msg_block, "Pause", () -> {
                        options.dismiss();
                        quickToggleExamPublish(exam, "paused");
                    });
                } else if ("draft".equals(targetMode)) {
                    statusSub.add(R.drawable.msg_edit, "Move to Draft", () -> {
                        options.dismiss();
                        quickToggleExamPublish(exam, "draft");
                    });
                } else if ("archived".equals(targetMode)) {
                    statusSub.add(R.drawable.msg_archive, "Archive", () -> {
                        options.dismiss();
                        quickArchiveExamWithUndo(exam);
                    });
                }
            }
            options.add(R.drawable.msg_folders, "Publish / Status...", () -> options.openSwipeback(statusSub));
            options.add(R.drawable.msg_select, "Select Multiple", () -> startMultiSelectMode(exam));
            options.add(R.drawable.msg_openin, "Preview as Student", () -> previewExamAsStudent(exam));
            options.add(R.drawable.msg_delete, "Delete", true, () -> confirmSafeDeleteExam(exam));
        } else {
            options.add(R.drawable.msg_openin, "Preview as Student", () -> previewExamAsStudent(exam));
        }
        options.show();
        return true;
    }

    private void showAddExamChooser() {
        EveAdminUiChrome.safePresentFragment(
                this, EveAdminExamEditorFragment.forCreateExam(this::reloadAndNotify));
    }

    private void showSmartSortSheet() {
        final int[] modes = new int[] { SORT_MANUAL, SORT_NEEDS_ATTENTION, SORT_MOST_TESTS, SORT_NAME_AZ };
        final String[] rawLabels = new String[] {
                "Manual Order",
                "Needs Attention (Missing Syllabus / 0 Tests / Config)",
                "Most Tests",
                "Name A\u2013Z"
        };
        CharSequence[] labels = new CharSequence[modes.length];
        for (int i = 0; i < modes.length; i++) {
            labels[i] = (sortMode == modes[i] ? "\u2713 " : "") + rawLabels[i];
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Sort Exams",
                labels,
                new int[] { R.drawable.msg_list, R.drawable.msg_warning, R.drawable.msg_stats, R.drawable.menu_sort_date },
                which -> {
                    if (which >= 0 && which < modes.length) {
                        if (reorderMode) toggleReorderMode(false);
                        sortMode = modes[which];
                        applyFilter();
                    }
                });
    }

    private void startMultiSelectMode(@Nullable EveAdminModels.AdminExamItem initialExam) {
        if (reorderMode) toggleReorderMode(false);
        selectionMode = true;
        selectedIds.clear();
        if (initialExam != null) {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, initialExam.id);
        } else if (!filteredExams.isEmpty()) {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, filteredExams.get(0).id);
        } else {
            selectionMode = false;
        }
        updateList();
    }

    private void clearMultiSelect() {
        selectionMode = false;
        selectedIds.clear();
        EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        updateList();
    }

    public static final class BulkStatusUpdateResult {
        public final int succeeded;
        public final int failed;
        public final String firstError;

        public BulkStatusUpdateResult(int succeeded, int failed, @Nullable String firstError) {
            this.succeeded = Math.max(0, succeeded);
            this.failed = Math.max(0, failed);
            this.firstError = firstError != null ? firstError.trim() : "";
        }
    }

    @NonNull
    public static String formatBulkUpdateMessage(
            int succeeded,
            int failed,
            @NonNull String label,
            @Nullable String firstError) {
        String errSuffix = firstError != null && !firstError.trim().isEmpty() ? (": " + firstError.trim()) : "";
        if (failed <= 0) {
            return "Updated " + succeeded + " exam(s) to " + label;
        }
        if (succeeded > 0) {
            return "Updated " + succeeded + " exam(s) to " + label + "; " + failed + " failed" + errSuffix;
        }
        return "Failed to update " + failed + " exam(s) to " + label + errSuffix;
    }

    private void applyBulkPublishMode(@NonNull String targetMode) {
        if (destroyed || selectedIds.isEmpty()) return;
        List<EveAdminModels.AdminExamItem> targets = new ArrayList<>();
        for (EveAdminModels.AdminExamItem e : exams) {
            if (e != null && selectedIds.contains(e.id)) {
                targets.add(e);
            }
        }
        if (targets.isEmpty()) {
            clearMultiSelect();
            return;
        }
        clearMultiSelect();
        String label = EveAdminDialogUi.formatPublishModeLabel(targetMode);
        BulletinFactory.of(this).createSimpleBulletin(
                R.raw.info, "Updating " + targets.size() + " exam(s) to " + label + "...").show();
        EveAdminRepository.ResultCallback<BulkStatusUpdateResult> cb =
                new EveAdminRepository.ResultCallback<BulkStatusUpdateResult>() {
            @Override
            public void onSuccess(BulkStatusUpdateResult res) {
                if (destroyed || res == null) return;
                String msg = formatBulkUpdateMessage(res.succeeded, res.failed, label, res.firstError);
                if (res.failed > 0) {
                    BulletinFactory.of(EveAdminExamsFragment.this).createErrorBulletin(msg).show();
                } else {
                    BulletinFactory.of(EveAdminExamsFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, msg).show();
                }
                reloadAndNotify();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this).createErrorBulletin(
                        message != null ? message : "Bulk update failed.").show();
                reloadAndNotify();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            int succeeded = 0;
            int failed = 0;
            String firstError = "";
            for (EveAdminModels.AdminExamItem item : targets) {
                try {
                    repo.updateExam(token, item.id, item.examName, item.category, item.timeLimitMinutes,
                            item.questionCount, item.negativeMarkingText, targetMode);
                    succeeded++;
                } catch (Exception ex) {
                    failed++;
                    if (firstError.isEmpty() && ex.getMessage() != null) {
                        firstError = ex.getMessage();
                    }
                }
            }
            repo.postSuccess(cb, new BulkStatusUpdateResult(succeeded, failed, firstError));
        });
    }

    private void quickToggleExamPublish(@NonNull EveAdminModels.AdminExamItem exam, @NonNull String targetMode) {
        if ("archived".equals(targetMode)) {
            quickArchiveExamWithUndo(exam);
            return;
        }
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                org.telegram.ui.eve.exams.EveExamRepository.getInstance().loadExams(true);
                BulletinFactory.of(EveAdminExamsFragment.this).createSimpleBulletin(R.raw.contact_check, msg).show();
                reloadAndNotify();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to update exam status.").show();
            }
        };
        final String successMsg;
        if ("live".equals(targetMode)) {
            successMsg = "Exam published Live";
        } else if ("paused".equals(targetMode)) {
            successMsg = "Exam paused";
        } else {
            successMsg = "Exam moved to Draft";
        }
        repo.runWithAdminToken(cb, token -> {
            repo.updateExam(token, exam.id, exam.examName, exam.category, exam.timeLimitMinutes,
                    exam.questionCount, exam.negativeMarkingText, targetMode);
            repo.postSuccess(cb, successMsg);
        });
    }

    private void quickArchiveExamWithUndo(@NonNull EveAdminModels.AdminExamItem exam) {
        final String previousMode = exam.publishMode != null && !exam.publishMode.trim().isEmpty()
                ? exam.publishMode.trim()
                : "live";
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void unused) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createUndoBulletin("Exam archived",
                                () -> restoreArchivedExam(exam.id, previousMode),
                                () -> {})
                        .show();
                reloadAndNotify();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createErrorBulletin(message != null ? message : "Could not archive exam.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.exams.archiveExam(token, exam.id);
            repo.postSuccess(cb, null);
        });
    }

    private void restoreArchivedExam(@NonNull String examId, @NonNull String previousMode) {
        if (destroyed) return;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void unused) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Exam restored").show();
                reloadAndNotify();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createErrorBulletin(message != null ? message : "Could not restore exam.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.exams.restoreExam(token, examId, previousMode);
            repo.postSuccess(cb, null);
        });
    }

    private void previewExamAsStudent(@NonNull EveAdminModels.AdminExamItem exam) {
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

    private void confirmSafeDeleteExam(@NonNull EveAdminModels.AdminExamItem exam) {
        int subCount = exam.parentExamId.trim().isEmpty()
                ? Math.max(exam.subExamCount, countSubExams(exam.id))
                : 0;
        EveAdminExamDetailFragment.promptSafeDeleteExam(
                this,
                repo,
                exam,
                subCount,
                () -> destroyed,
                () -> {
                    if (destroyed) return;
                    List<EveAdminModels.AdminExamItem> remaining = new ArrayList<>(exams.size());
                    for (EveAdminModels.AdminExamItem e : exams) {
                        if (e != null && !exam.id.equals(e.id) && !exam.id.equals(e.parentExamId.trim())) {
                            remaining.add(e);
                        }
                    }
                    exams = remaining;
                    applyFilter();
                    reloadAndNotify();
                });
    }
}
