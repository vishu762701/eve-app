package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamTestsFragment;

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
 * Edge-to-Edge Exam Directory for EVE Admin Control Center.
 * Supports 0ms SWR cache open, 2-tab status filter (Active | Drafts & Archived),
 * at-a-glance health signals, Smart Sort, Multi-Select Bulk Actions, Clone, and drag-to-reorder.
 */
public class EveAdminExamsFragment extends BaseFragment {

    public static final int TAB_ACTIVE = 0;
    public static final int TAB_DRAFTS_ARCHIVED = 1;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_ADD = 3;
    private static final int MENU_MORE = 4;
    private static final int SUB_SORT = 41;
    private static final int SUB_REORDER = 42;
    private static final int SUB_MULTI_SELECT = 43;
    private static final int SUB_FRESHNESS = 44;

    private static final int ACTION_BULK_LIVE = 51;
    private static final int ACTION_BULK_PAUSE = 52;
    private static final int ACTION_BULK_DRAFT = 53;
    private static final int ACTION_BULK_ARCHIVE = 54;

    public static final int SORT_MANUAL = 0;
    public static final int SORT_NEEDS_ATTENTION = 1;
    public static final int SORT_MOST_TESTS = 2;
    public static final int SORT_NAME_AZ = 3;

    private static final int ID_RETRY = 101;
    private static final int BASE_EXAM_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EveAdminUiChrome.PinnedTabs pinnedTabs;
    @Nullable private ActionBarMenuItem searchItem;
    @Nullable private SimpleActionBarMenuItem addMenuItem;
    @Nullable private SimpleActionBarMenuItem moreMenuItem;
    @Nullable private org.telegram.ui.ActionBar.ActionBarMenuSubItem reorderSubItem;

    private boolean loading = true;
    private boolean destroyed = false;
    private boolean reorderMode = false;
    private boolean selectionMode = false;
    private int statusFilter = TAB_ACTIVE;
    private int sortMode = SORT_MANUAL;
    private boolean forbidden = false;
    private String errorText = "";
    private String searchQuery = "";
    private final Set<String> selectedIds = new LinkedHashSet<>();

    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private final List<EveAdminModels.AdminExamItem> filteredExams = new ArrayList<>();
    private List<EveAdminModels.AdminGeneratedTestItem> generatedTests = Collections.emptyList();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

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

    private boolean canViewFreshness() {
        return EveAdminUiChrome.hasAnyCachedAdminRight(
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

    private boolean canOpenMockTests() {
        return EveAdminUiChrome.hasAnyCachedAdminRight(
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
    }

    private boolean canOpenTopics() {
        return EveAdminUiChrome.hasAnyCachedAdminRight(
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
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

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Exams",
                exams.isEmpty() ? null : exams.size() + " exams",
                false,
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
                        } else if (id == SUB_FRESHNESS) {
                            if (canViewFreshness()) openFreshnessPicker();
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
                () -> {
                    if (pinnedTabs != null) {
                        pinnedTabs.updateColors();
                    }
                }
        );
        final boolean allowManageExams = canManageExams();
        final boolean allowFreshness = canViewFreshness();
        listView = chrome.listView;
        listView.setReorderLongPressEnabled(allowManageExams);
        if (allowManageExams) {
            listView.listenReorder(this::handleExamsReorder);
        }
        pinnedTabs = EveAdminUiChrome.attachPinnedTabs(
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                new String[]{"Active", "Drafts & Archived"},
                statusFilter,
                page -> {
                    if (page != null && page >= TAB_ACTIVE && page <= TAB_DRAFTS_ARCHIVED && statusFilter != page) {
                        if (reorderMode) toggleReorderMode(false);
                        statusFilter = page;
                        applyFilter();
                    }
                }
        );

        if (simpleActionBar != null) {
            if (allowManageExams) {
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
            if (allowManageExams) {
                addMenuItem = menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
            }
            moreMenuItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreMenuItem.setContentDescription("Directory Options");
            moreMenuItem.addSubItem(SUB_SORT, R.drawable.menu_sort_date, "Smart Sort");
            if (allowManageExams) {
                reorderSubItem = moreMenuItem.addSubItem(SUB_REORDER, R.drawable.msg_list, "Reorder Exams");
                moreMenuItem.addSubItem(SUB_MULTI_SELECT, R.drawable.msg_select, "Select Multiple");
            }
            if (allowFreshness) {
                moreMenuItem.addSubItem(SUB_FRESHNESS, R.drawable.msg_stats, "Question Freshness");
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
        if (enable && (!searchQuery.trim().isEmpty() || statusFilter != TAB_ACTIVE || sortMode != SORT_MANUAL || filteredExams.size() < 2)) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.info, "Clear search, switch to Active tab & Manual Order to reorder.").show();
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
        if (filter == TAB_ACTIVE) {
            return !exam.isDraft() && !exam.isArchived();
        }
        if (filter == TAB_DRAFTS_ARCHIVED) {
            return exam.isDraft() || exam.isArchived();
        }
        return true;
    }

    private void applyFilter() {
        filteredExams.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminExamItem exam : exams) {
            boolean isTopLevel = exam.parentExamId.trim().isEmpty();
            if (!matchesStatusFilter(exam, statusFilter)) continue;
            if (q.isEmpty()) {
                if (isTopLevel) {
                    filteredExams.add(exam);
                }
            } else {
                String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).toLowerCase(Locale.US);
                if (plainName.contains(q)
                        || exam.examName.toLowerCase(Locale.US).contains(q)
                        || exam.category.toLowerCase(Locale.US).contains(q)) {
                    filteredExams.add(exam);
                }
            }
        }
        Map<String, Integer> subCounts = new HashMap<>();
        Map<String, Integer> testCounts = new HashMap<>();
        for (EveAdminModels.AdminExamItem ex : filteredExams) {
            if (ex == null) continue;
            subCounts.put(ex.id, ex.parentExamId.trim().isEmpty() ? countSubExams(ex.id) : 0);
            testCounts.put(ex.id, countTestsForExamTree(ex.id));
        }
        sortExams(filteredExams, sortMode, testCounts, subCounts);

        if (searchItem != null) {
            searchItem.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (moreMenuItem != null) {
            moreMenuItem.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (reorderSubItem != null) {
            boolean canReorder = q.isEmpty() && statusFilter == TAB_ACTIVE && sortMode == SORT_MANUAL && filteredExams.size() > 1;
            reorderSubItem.setVisibility(canReorder || reorderMode ? View.VISIBLE : View.GONE);
        }
        if (pinnedTabs != null) {
            pinnedTabs.tabsContainer.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (chrome != null) {
            chrome.setExtraTopInsetPx(exams.isEmpty() ? 0 : dp(EveAdminUiChrome.TABS_BAR_HEIGHT_DP));
        }
        if (simpleActionBar != null) {
            if (reorderMode) {
                simpleActionBar.setSubtitle("Hold & drag exams to reorder Home order");
            } else {
                String sortTag = sortMode == SORT_MANUAL ? "" : (" \u2022 " + getSortModeLabel(sortMode));
                simpleActionBar.setSubtitle((q.isEmpty()
                        ? filteredExams.size() + " exams"
                        : filteredExams.size() + " matching") + sortTag);
            }
        }
        updateList();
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

    private static int computeAttentionScore(@NonNull EveAdminModels.AdminExamItem exam, int testCount, int subCount) {
        if (subCount > 0) {
            return testCount == 0 ? 1 : 0;
        }
        int score = 0;
        boolean hasSyllabus = !exam.syllabusFileName.trim().isEmpty() || !exam.syllabusUrl.trim().isEmpty();
        if (!hasSyllabus) score += 2;
        if (testCount == 0) score += 2;
        if (!exam.autoGenerationEnabled) score += 1;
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
        if (subCount > 0) {
            return subCount + (subCount == 1 ? " sub-exam" : " sub-exams")
                    + " \u2022 " + testCount + (testCount == 1 ? " test" : " tests");
        }
        StringBuilder sub = new StringBuilder();
        if (!exam.parentExamId.trim().isEmpty()) {
            sub.append("Sub-exam \u2022 ");
        }
        sub.append(testCount).append(testCount == 1 ? " test" : " tests");
        if (topicCount >= 0) {
            sub.append(" \u2022 ").append(topicCount).append(topicCount == 1 ? " topic" : " topics");
        } else {
            boolean hasSyllabus = !exam.syllabusFileName.trim().isEmpty() || !exam.syllabusUrl.trim().isEmpty();
            sub.append(hasSyllabus ? " \u2022 Syllabus \u2713" : " \u2022 No Syllabus");
        }
        sub.append(exam.autoGenerationEnabled ? " \u2022 Auto ON" : " \u2022 Auto OFF");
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

    private int countTestsForExamTree(String examId) {
        int total = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : generatedTests) {
            if (examId.equals(t.examId)) {
                total++;
                continue;
            }
            for (EveAdminModels.AdminExamItem child : exams) {
                if (examId.equals(child.parentExamId.trim()) && child.id.equals(t.examId)) {
                    total++;
                    break;
                }
            }
        }
        return total;
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && exams.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState(
                        forbidden ? "Permission Required" : "Couldn't Load Exams",
                        forbidden ? "Your admin role does not include permission to view the exam catalog." : errorText,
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
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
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

        if (!exams.isEmpty()) {
            items.add(UItem.asSpace(dp(EveAdminUiChrome.TABS_BAR_HEIGHT_DP)));
        }

        if (filteredExams.isEmpty()) {
            return;
        }

        if (reorderMode && adapter != null) {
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
            int subCount = exam.parentExamId.trim().isEmpty() ? countSubExams(exam.id) : 0;
            int testCount = countTestsForExamTree(exam.id);
            int topicCount = subCount > 0 ? -1 : (exam.topicCount >= 0 ? exam.topicCount : repo.exams.getCachedTopicCount(exam.id));
            boolean isSelected = selectionMode && selectedIds.contains(exam.id);
            if (isSelected) {
                statusLabel = "\u2713 Selected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            }
            String subText = buildExamRowSubtitle(exam, subCount, testCount, topicCount);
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
        if (reorderMode && adapter != null) {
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
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(exam, generatedTests, this::reload));
            }
        }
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
        boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
        boolean hasSubs = exam.parentExamId.trim().isEmpty() && countSubExams(exam.id) > 0;
        ItemOptions options = ItemOptions.makeOptions(this, view);
        if (!hasSubs) {
            if (canOpenMockTests()) {
                options.add(R.drawable.msg_list, "Mock Tests", () ->
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(exam)));
            }
            if (canOpenTopics()) {
                options.add(R.drawable.msg_folders, "Topics & Topic Tests", () ->
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamTopicsFragment(exam, this::reload)));
            }
            if (canViewFreshness()) {
                options.add(R.drawable.msg_stats, "Question Freshness", () ->
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionFreshnessFragment(exam)));
            }
        }
        if (allowManageExams) {
            options.add(R.drawable.msg_edit, "Edit Settings", () ->
                    EveAdminUiChrome.safePresentFragment(this, EveAdminExamEditorFragment.forEditExam(exam, this::reload)));
            options.add(R.drawable.msg_copy, "Clone / Duplicate", () ->
                    EveAdminUiChrome.safePresentFragment(this, EveAdminExamEditorFragment.forCloneExam(exam, this::reload)));
            options.add(canPublish ? R.drawable.msg_select : R.drawable.msg_block,
                    canPublish ? "Publish Live" : "Pause Exam",
                    () -> quickToggleExamPublish(exam, canPublish ? "live" : "paused"));
        }
        options.add(R.drawable.msg_openin, "Preview as Student", () -> previewExamAsStudent(exam));
        if (allowManageExams) {
            options.add(R.drawable.msg_select, "Select Multiple", () -> startMultiSelectMode(exam));
            options.add(R.drawable.msg_delete, "Delete Exam", true, () -> confirmDeleteExamWithUndo(exam));
        }
        options.show();
        return true;
    }

    private void showAddExamChooser() {
        View anchor = addMenuItem != null ? addMenuItem : listView;
        if (anchor == null) {
            EveAdminUiChrome.safePresentFragment(
                    this, EveAdminExamEditorFragment.forCreateExam(this::reload));
            return;
        }
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        options.add(R.drawable.msg_add, "Create Custom Exam", () ->
                EveAdminUiChrome.safePresentFragment(
                        this, EveAdminExamEditorFragment.forCreateExam(this::reload)));
        options.add(R.drawable.msg_bot, "Auto-Discover Indian Exams (AI)", () ->
                EveAdminUiChrome.safePresentFragment(
                        this, new EveAdminExamDiscoverFragment(this::reload)));
        options.show();
    }

    private void openFreshnessPicker() {
        List<EveAdminModels.AdminExamItem> leafExams = new ArrayList<>();
        for (EveAdminModels.AdminExamItem item : exams) {
            if (item == null) continue;
            if (item.parentExamId.trim().isEmpty() && countSubExams(item.id) > 0) continue;
            leafExams.add(item);
        }
        if (leafExams.isEmpty()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Create a leaf exam or sub-exam first.").show();
            return;
        }
        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPickerFragment(
                "Question Freshness",
                "Pick exam to scan",
                EveAdminControlCenterActivity.KEY_LAST_PROMPT_EXAM_ID,
                leafExams,
                (pickerFragment, picked, all) -> EveAdminUiChrome.safePresentFragment(
                        pickerFragment, new EveAdminQuestionFreshnessFragment(picked), true)));
    }

    private void showSmartSortSheet() {
        final int[] modes = new int[] { SORT_MANUAL, SORT_NEEDS_ATTENTION, SORT_MOST_TESTS, SORT_NAME_AZ };
        final String[] rawLabels = new String[] {
                "Manual Order",
                "Needs Attention (Missing Syllabus / 0 Tests)",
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
        EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
            @Override
            public void onSuccess(Integer count) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this).createSimpleBulletin(
                        R.raw.contact_check, "Updated " + count + " exam(s) to " + label).show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this).createErrorBulletin(
                        message != null ? message : "Bulk update failed.").show();
                reload();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            int updated = 0;
            for (EveAdminModels.AdminExamItem item : targets) {
                repo.updateExam(token, item.id, item.examName, item.category, item.timeLimitMinutes,
                        item.questionCount, item.negativeMarkingText, targetMode);
                updated++;
            }
            repo.postSuccess(cb, updated);
        });
    }

    private void quickToggleExamPublish(@NonNull EveAdminModels.AdminExamItem exam, @NonNull String targetMode) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this).createSimpleBulletin(R.raw.contact_check, msg).show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to update exam status.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateExam(token, exam.id, exam.examName, exam.category, exam.timeLimitMinutes,
                    exam.questionCount, exam.negativeMarkingText, targetMode);
            repo.postSuccess(cb, "live".equals(targetMode) ? "Exam published LIVE" : "Exam paused");
        });
    }

    private void previewExamAsStudent(@NonNull EveAdminModels.AdminExamItem exam) {
        EveExamModels.ExamSummary summary = new EveExamModels.ExamSummary(
                exam.id, exam.examName, exam.timeLimitMinutes, exam.category,
                exam.questionCount, exam.testNumber, exam.negativeMarkingText,
                exam.parentExamId, exam.publishMode, exam.lastGenerationTimeMs, 0, exam.testNumber, 0,
                false, exam.avatarUrl, exam.avatarEmoji, exam.avatarColor,
                exam.syllabusUrl, exam.syllabusFileName, exam.cutoffs, exam.autoGenCount);
        EveAdminUiChrome.safePresentFragment(this, new EveExamTestsFragment(summary));
    }

    private void confirmDeleteExamWithUndo(EveAdminModels.AdminExamItem exam) {
        if (getParentActivity() == null || exam == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle("Delete Exam")
                .setMessage("Delete \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + "\" and its sub-data?")
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    final List<EveAdminModels.AdminExamItem> prev = new ArrayList<>(exams);
                    List<EveAdminModels.AdminExamItem> remaining = new ArrayList<>(exams.size());
                    for (EveAdminModels.AdminExamItem e : exams) {
                        if (!exam.id.equals(e.id)) remaining.add(e);
                    }
                    EveAdminUiChrome.runWithUndo(
                            this,
                            "Exam deleted",
                            () -> {
                                exams = remaining;
                                applyFilter();
                            },
                            () -> {
                                if (destroyed) return;
                                exams = prev;
                                applyFilter();
                            },
                            () -> {
                                EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                                    @Override public void onSuccess(Void data) { if (!destroyed) reload(); }
                                    @Override public void onError(String message, int httpStatus) {
                                        if (destroyed) return;
                                        exams = prev;
                                        applyFilter();
                                        BulletinFactory.of(EveAdminExamsFragment.this)
                                                .createErrorBulletin(message != null ? message : "Delete failed.").show();
                                    }
                                };
                                repo.runWithAdminToken(cb, token -> {
                                    repo.deleteExam(token, exam.id);
                                    repo.postSuccess(cb, null);
                                });
                            });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
