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
import java.util.List;
import java.util.Locale;

/**
 * Edge-to-Edge Exam Directory for EVE Admin Control Center.
 * Supports status filter (All / Live / Paused / Draft / Archived),
 * clean non-truncating sub-exam/test/question counts, and persisted drag-to-reorder.
 */
public class EveAdminExamsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_REORDER = 2;
    private static final int MENU_ADD = 3;

    private static final int FILTER_ALL = 0;
    private static final int FILTER_LIVE = 1;
    private static final int FILTER_PAUSED = 2;
    private static final int FILTER_DRAFT = 3;
    private static final int FILTER_ARCHIVED = 4;

    private static final int ID_RETRY = 101;
    private static final int BASE_EXAM_ID = 1000;

    private static final int TABS_BAR_HEIGHT_DP = 44;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private FrameLayout tabsContainer;
    @Nullable private ViewPagerFixed.TabsView statusTabsView;
    @Nullable private View tabsDividerView;
    @Nullable private ActionBarMenuItem searchItem;
    @Nullable private SimpleActionBarMenuItem reorderMenuItem;

    private boolean loading = true;
    private boolean destroyed = false;
    private boolean reorderMode = false;
    private int statusFilter = FILTER_ALL;
    private String errorText = "";
    private String searchQuery = "";

    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private final List<EveAdminModels.AdminExamItem> filteredExams = new ArrayList<>();
    private List<EveAdminModels.AdminGeneratedTestItem> generatedTests = Collections.emptyList();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);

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
        if (cachedCatalog != null && !cachedCatalog.exams.isEmpty()) {
            exams = cachedCatalog.exams;
            generatedTests = cachedCatalog.generatedTests;
        } else {
            EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
            if (cached != null) {
                exams = cached.exams;
                generatedTests = cached.generatedTests;
            }
        }
        loading = exams.isEmpty();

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
                            if (reorderMode) toggleReorderMode(false);
                            else finishFragment();
                        } else if (id == MENU_REORDER) {
                            toggleReorderMode(!reorderMode);
                        } else if (id == MENU_ADD) {
                            EveAdminDialogs.showCreateOrEditExamDialog(
                                    EveAdminExamsFragment.this, repo, null, EveAdminExamsFragment.this::reload);
                        }
                    }
                },
                this::updateTabsColors
        );
        listView = chrome.listView;
        listView.setReorderLongPressEnabled(true);
        listView.listenReorder(this::handleExamsReorder);
        setupPinnedStatusTabs(context);

        if (simpleActionBar != null) {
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
            reorderMenuItem = menu.addItem(MENU_REORDER, R.drawable.msg_list, getResourceProvider());
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
        }

        applyFilter();
        fragmentView = chrome.rootView;
        reload();
        return chrome.rootView;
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
        autoSync.destroy();
        super.onFragmentDestroy();
    }

    private void toggleReorderMode(boolean enable) {
        if (enable && (!searchQuery.trim().isEmpty() || statusFilter != FILTER_ALL || filteredExams.size() < 2)) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Clear search & set filter to All to reorder exams.").show();
            return;
        }
        reorderMode = enable;
        if (reorderMenuItem != null) {
            reorderMenuItem.setIcon(reorderMode ? R.drawable.ic_ab_done : R.drawable.msg_list);
        }
        if (listView != null) {
            listView.allowReorder(reorderMode);
        }
        applyFilter();
    }

    public void reload() {
        if (destroyed) return;
        loading = exams.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed) return;
                loading = false;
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

    private static boolean matchesStatusFilter(@NonNull EveAdminModels.AdminExamItem exam, int filter) {
        if (filter == FILTER_ALL) return true;
        if (filter == FILTER_LIVE) return !exam.isPaused() && !exam.isArchived() && !exam.isDraft();
        if (filter == FILTER_PAUSED) return exam.isPaused();
        if (filter == FILTER_DRAFT) return exam.isDraft();
        if (filter == FILTER_ARCHIVED) return exam.isArchived();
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
        if (searchItem != null) {
            searchItem.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (reorderMenuItem != null) {
            boolean canReorder = q.isEmpty() && statusFilter == FILTER_ALL && filteredExams.size() > 1;
            reorderMenuItem.setVisibility(canReorder || reorderMode ? View.VISIBLE : View.GONE);
        }
        if (tabsContainer != null) {
            tabsContainer.setVisibility(exams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (chrome != null) {
            chrome.setExtraTopInsetPx(exams.isEmpty() ? 0 : dp(TABS_BAR_HEIGHT_DP));
        }
        if (simpleActionBar != null) {
            if (reorderMode) {
                simpleActionBar.setSubtitle("Hold & drag exams to reorder Home order");
            } else {
                simpleActionBar.setSubtitle(q.isEmpty()
                        ? filteredExams.size() + " exams"
                        : filteredExams.size() + " matching");
            }
        }
        updateList();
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
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && exams.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Exams", errorText, this::reload);
            } else if (!loading && exams.isEmpty()) {
                chrome.showEmptyState(
                        "No Exams Yet",
                        "Tap + in the top bar to create your first exam.",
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
            items.add(UItem.asSpace(dp(TABS_BAR_HEIGHT_DP)));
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

            StringBuilder sub = new StringBuilder();
            if (!exam.parentExamId.trim().isEmpty()) {
                sub.append("Sub-exam \u2022 ");
            }
            sub.append(exam.category).append(" \u2022 ")
                    .append(testCount).append(testCount == 1 ? " test" : " tests")
                    .append(" \u2022 ").append(exam.questionCount).append(" Qs");
            if (subCount > 0) {
                sub.append(" \u2022 ").append(subCount).append(subCount == 1 ? " sub-exam" : " sub-exams");
            }
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_EXAM_ID + i,
                    exam,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            exam.id,
                            exam.examName,
                            sub.toString(),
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

        List<EveAdminModels.AdminExamItem> merged = new ArrayList<>(nextTop);
        for (EveAdminModels.AdminExamItem e : prevExams) {
            if (!e.parentExamId.trim().isEmpty()) {
                merged.add(e);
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
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(exam, generatedTests, this::reload));
            }
        }
    }

    private void setupPinnedStatusTabs(Context context) {
        if (chrome == null || chrome.rootView == null) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        tabsContainer = new FrameLayout(context);
        statusTabsView = new ViewPagerFixed.TabsView(context, true, ViewPagerFixed.SELECTOR_TYPE_BUBBLE_STYLE, rp);
        statusTabsView.setColors(
                Theme.key_windowBackgroundWhiteBlueText,
                Theme.key_windowBackgroundWhiteBlueText,
                Theme.key_windowBackgroundWhiteGrayText,
                Theme.key_listSelector,
                Theme.key_windowBackgroundWhite
        );
        String[] labels = new String[]{"All", "Live", "Paused", "Draft", "Archived"};
        for (int i = 0; i < labels.length; i++) {
            statusTabsView.addTab(i, labels[i]);
        }
        statusTabsView.finishAddingTabs();
        statusTabsView.setDelegate(new ViewPagerFixed.TabsView.TabsViewDelegate() {
            @Override
            public void onPageSelected(int page, boolean forward) {
                if (page >= FILTER_ALL && page <= FILTER_ARCHIVED && statusFilter != page) {
                    if (reorderMode) toggleReorderMode(false);
                    statusFilter = page;
                    applyFilter();
                }
            }
        });
        tabsContainer.addView(statusTabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        tabsDividerView = new View(context);
        tabsContainer.addView(tabsDividerView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM));

        int initialTop = AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight();
        FrameLayout.LayoutParams lp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, TABS_BAR_HEIGHT_DP, Gravity.TOP, 0, 0, 0, 0);
        lp.topMargin = initialTop;
        int insertIdx = simpleActionBar != null ? chrome.rootView.indexOfChild(simpleActionBar) : chrome.rootView.getChildCount();
        if (insertIdx < 0) {
            insertIdx = chrome.rootView.getChildCount();
        }
        chrome.rootView.addView(tabsContainer, insertIdx, lp);
        if (simpleActionBar != null) {
            simpleActionBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (tabsContainer == null) return;
                int topY = Math.max(AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight(), b);
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) tabsContainer.getLayoutParams();
                if (mlp != null && mlp.topMargin != topY) {
                    mlp.topMargin = topY;
                    tabsContainer.post(() -> {
                        if (tabsContainer != null) {
                            tabsContainer.requestLayout();
                        }
                    });
                }
            });
        }
        updateTabsColors();
    }

    private void updateTabsColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        if (tabsContainer != null) {
            tabsContainer.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
        }
        if (tabsDividerView != null) {
            tabsDividerView.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        }
        if (statusTabsView != null) {
            statusTabsView.updateColors();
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
        boolean canPublish = exam.isPaused() || exam.isArchived() || exam.isDraft();
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(R.drawable.msg_list, "Mock Tests", () ->
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(exam)));
        options.add(R.drawable.msg_edit, "Edit Settings", () ->
                EveAdminDialogs.showCreateOrEditExamDialog(this, repo, exam, this::reload));
        options.add(canPublish ? R.drawable.msg_select : R.drawable.msg_block,
                canPublish ? "Publish Live" : "Pause Exam",
                () -> quickToggleExamPublish(exam, canPublish ? "live" : "paused"));
        options.add(R.drawable.msg_openin, "Preview as Student", () -> previewExamAsStudent(exam));
        options.add(R.drawable.msg_delete, "Delete Exam", true, () -> confirmDeleteExamWithUndo(exam));
        options.show();
        return true;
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
