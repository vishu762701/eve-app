package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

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
import org.telegram.ui.ActionBar.Theme;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Generated-Test Review Queue with 4 dedicated tabs & counts:
 * Pending, Approved (live), Rejected, and Failed generation.
 * Supports rich row metadata (decoded exam name, test #, Q count, generated time, AI provider),
 * Detail Preview screen, ActionMode bulk Approve / Reject, and Failed Generation retry.
 */
public class EveAdminGeneratedTestsReviewFragment extends BaseFragment {

    public static final int TAB_PENDING = 0;
    public static final int TAB_APPROVED = 1;
    public static final int TAB_REJECTED = 2;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 4;
    private static final int SUB_APPROVE_ALL_CLEAN = 11;
    private static final int SUB_GEN_HISTORY = 12;
    private static final int ACTION_BULK_APPROVE = 10;
    private static final int ACTION_BULK_REJECT = 11;
    private static final int ID_RETRY = 101;
    static final int ID_APPROVE_ALL_CLEAN = 102;
    private static final int BASE_TEST_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable private final String scopedExamId;
    @Nullable private final String scopedExamName;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EveAdminUiChrome.PagerTabs pagerTabs;
    @Nullable private ActionBarMenuItem searchItem;
    @Nullable private ActionBarMenuSubItem approveAllCleanSubItem;
    @Nullable private ActionBarMenuSubItem genHistorySubItem;

    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> allTests = Collections.emptyList();
    private final List<EveAdminModels.AdminGeneratedTestItem> pendingTests = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> approvedTests = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> rejectedTests = new ArrayList<>();
    private final List<EveAdminModels.FailedGenerationItem> failedEntries = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> visibleTests = new ArrayList<>();
    private final List<EveAdminModels.FailedGenerationItem> visibleFailures = new ArrayList<>();
    private final Map<String, EveAdminModels.AdminExamItem> examMap = new HashMap<>();
    private final Set<String> selectedIds = new HashSet<>();

    private int activeTab;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminGeneratedTestsReviewFragment() {
        this(TAB_PENDING, null, null);
    }

    public EveAdminGeneratedTestsReviewFragment(int initialTab) {
        this(initialTab, null, null);
    }

    public EveAdminGeneratedTestsReviewFragment(@Nullable String scopedExamId, @Nullable String scopedExamName) {
        this(TAB_PENDING, scopedExamId, scopedExamName);
    }

    public EveAdminGeneratedTestsReviewFragment(int initialTab, @Nullable String scopedExamId, @Nullable String scopedExamName) {
        this.activeTab = Math.max(TAB_PENDING, Math.min(TAB_REJECTED, initialTab));
        String cleanId = scopedExamId != null ? scopedExamId.trim() : "";
        String cleanName = scopedExamName != null ? scopedExamName.trim() : "";
        this.scopedExamId = cleanId.isEmpty() ? null : cleanId;
        this.scopedExamName = cleanName.isEmpty() ? null : cleanName;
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

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Test Review Queue",
                loading ? "Loading..." : buildHeaderSubtitle(),
                true,
                true,
                this::fillItems,
                this::onClick,
                this::onLongClick,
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
                        } else if (id == SUB_APPROVE_ALL_CLEAN) {
                            confirmApproveAllClean();
                        } else if (id == SUB_GEN_HISTORY) {
                            showGenerationHistoryDialog();
                        }
                    }
                },
                () -> {
                    if (pagerTabs != null) {
                        pagerTabs.updateColors();
                    }
                }
        );
        pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                this,
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                true,
                Theme.key_windowBackgroundGray,
                buildTabLabels(),
                activeTab,
                this::fillTabItems,
                (tabIdx, item, view, pos, x, y) -> {
                    activeTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    onClick(item, view, pos, x, y);
                },
                (tabIdx, item, view, pos, x, y) -> {
                    activeTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    return onLongClick(item, view, pos, x, y);
                },
                tab -> {
                    if (tab != null && tab >= 0 && tab <= 2) {
                        if (activeTab != tab) clearMultiSelect();
                        activeTab = tab;
                        listView = pagerTabs.getActiveListView();
                        applyFilter();
                    }
                }
        );
        listView = pagerTabs.getActiveListView();

        if (simpleActionBar != null) {
            SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            actionMode.addItem(ACTION_BULK_APPROVE, R.drawable.ic_ab_done, getResourceProvider());
            actionMode.addItem(ACTION_BULK_REJECT, R.drawable.msg_block, getResourceProvider());

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search test, exam or provider", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.setContentDescription("More options");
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
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t == null) continue;
            int tab = classifyReviewTab(t);
            if (tab == TAB_APPROVED) approvedTests.add(t);
            else if (tab == TAB_REJECTED) rejectedTests.add(t);
            else pendingTests.add(t);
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
                        updateList();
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

    private String buildHeaderSubtitle() {
        String counts = pendingTests.size() + " pending \u2022 " + approvedTests.size() + " approved";
        if (!TextUtils.isEmpty(scopedExamId)) {
            String scopeLabel = EveAnimatedEmojiHelper.stripMarkupToPlainText(
                    !TextUtils.isEmpty(scopedExamName) ? scopedExamName : scopedExamId);
            return scopeLabel + " \u2022 " + counts;
        }
        return counts;
    }

    private void applyFilter() {
        visibleTests.clear();
        visibleFailures.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";

        List<EveAdminModels.AdminGeneratedTestItem> src =
                activeTab == TAB_APPROVED ? approvedTests : (activeTab == TAB_REJECTED ? rejectedTests : pendingTests);
        for (EveAdminModels.AdminGeneratedTestItem t : src) {
            String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.title).toLowerCase(Locale.US);
            String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.examName).toLowerCase(Locale.US);
            String prov = t.providerDisplayLabel().toLowerCase(Locale.US);
            if (q.isEmpty() || plainTitle.contains(q) || plainExam.contains(q)
                    || t.testNumber.toLowerCase(Locale.US).contains(q) || prov.contains(q)) {
                visibleTests.add(t);
            }
        }
        for (EveAdminModels.FailedGenerationItem f : failedEntries) {
            String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(f.examName).toLowerCase(Locale.US);
            if (q.isEmpty() || plainExam.contains(q) || f.errorMessage.toLowerCase(Locale.US).contains(q)) {
                visibleFailures.add(f);
            }
        }
        if (searchItem != null) {
            boolean hasAny = !allTests.isEmpty() || !failedEntries.isEmpty();
            searchItem.setVisibility(hasAny ? View.VISIBLE : View.GONE);
        }
        if (pagerTabs != null) {
            pagerTabs.setTabs(buildTabLabels(), activeTab);
        }
        EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, "Test Review Queue", buildHeaderSubtitle());
        updateList();
    }

    private List<EveAdminModels.AdminGeneratedTestItem> getVisibleTestsForTab(int tabIndex) {
        List<EveAdminModels.AdminGeneratedTestItem> out = new ArrayList<>();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        List<EveAdminModels.AdminGeneratedTestItem> src =
                tabIndex == TAB_APPROVED ? approvedTests : (tabIndex == TAB_REJECTED ? rejectedTests : pendingTests);
        for (EveAdminModels.AdminGeneratedTestItem t : src) {
            String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.title).toLowerCase(Locale.US);
            String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.examName).toLowerCase(Locale.US);
            String prov = t.providerDisplayLabel().toLowerCase(Locale.US);
            if (q.isEmpty() || plainTitle.contains(q) || plainExam.contains(q)
                    || t.testNumber.toLowerCase(Locale.US).contains(q) || prov.contains(q)) {
                out.add(t);
            }
        }
        return out;
    }

    private void updateList() {
        if (pagerTabs != null) {
            listView = pagerTabs.getActiveListView();
            pagerTabs.updateAll(EveAdminUiChrome.shouldAnimateListUpdates(this));
            for (int tab = 0; tab < 3; tab++) {
                if (!loading && allTests.isEmpty() && failedEntries.isEmpty() && !errorText.isEmpty()) {
                    pagerTabs.showEmptyState(tab, "Couldn't Load Review Queue", errorText,
                            org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS, "Retry", this::reload);
                } else if (!loading && getVisibleTestsForTab(tab).isEmpty()) {
                    String title;
                    String sub;
                    int stickerType = org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS;
                    if (!searchQuery.trim().isEmpty()) {
                        title = "No Matching Tests";
                        sub = "No tests matched \"" + searchQuery.trim() + "\".";
                        stickerType = org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_SEARCH;
                    } else if (tab == TAB_PENDING) {
                        title = "All Caught Up";
                        sub = !TextUtils.isEmpty(scopedExamId)
                                ? "Nothing is waiting for review in this exam."
                                : "Nothing is waiting for review.";
                    } else if (tab == TAB_APPROVED) {
                        title = "No Approved Tests";
                        sub = "No approved live tests yet.";
                    } else {
                        title = "No Rejected Tests";
                        sub = "No rejected tests right now.";
                    }
                    pagerTabs.showEmptyState(tab, title, sub, stickerType, null, null);
                } else {
                    pagerTabs.hideEmptyState(tab);
                }
            }
        }
    }

    private String[] buildTabLabels() {
        return new String[]{
                "Pending (" + pendingTests.size() + ")",
                "Approved (" + approvedTests.size() + ")",
                "Rejected (" + rejectedTests.size() + ")"
        };
    }

    private void syncOverflowLabels() {
        int cleanCount = countCleanPendingTests();
        if (approveAllCleanSubItem != null) {
            approveAllCleanSubItem.setVisibility(cleanCount > 0 ? View.VISIBLE : View.GONE);
            approveAllCleanSubItem.setText("Approve All Clean (" + cleanCount + ")");
        }
        if (genHistorySubItem != null) {
            genHistorySubItem.setText("Generation History (" + failedEntries.size() + ")");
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
        fillTabItems(activeTab, items, adapter);
    }

    private void fillTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        syncOverflowLabels();
        items.add(UItem.asSpace(dp(8)));

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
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

        if (tabIndex == TAB_PENDING) {
            int cleanPending = countCleanPendingTests();
            if (cleanPending > 0) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_APPROVE_ALL_CLEAN,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.ic_ab_done,
                        "Approve All Clean (" + cleanPending + ")",
                        "Server re-verifies zero structural errors or near-duplicates before publishing",
                        "Approve"));
                items.add(UItem.asShadow(null));
            }
        }

        List<EveAdminModels.AdminGeneratedTestItem> tabTests =
                (tabIndex == activeTab) ? visibleTests : getVisibleTestsForTab(tabIndex);
        if (tabTests.isEmpty()) {
            return;
        }

        for (int i = 0; i < tabTests.size(); i++) {
            EveAdminModels.AdminGeneratedTestItem t = tabTests.get(i);
            boolean selected = selectedIds.contains(t.id);
            String badge;
            int badgeStyle;
            String diffChip = selected ? "" : t.getDifficultyDisplayLabel();
            int diffStyle = EveAdminGeneratedTestsFragment.resolveDifficultyBadgeStyle(t.difficulty);
            if (selected) {
                badge = "\u2713 Selected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            } else {
                badge = resolveReviewBadgeLabel(tabIndex, t);
                badgeStyle = resolveReviewBadgeStyle(tabIndex, t);
            }

            String timeStr = t.generatedAtMs > 0L ? EveAdminUiChrome.formatDateTime(t.generatedAtMs) : "Recent";
            String examLabel = EveAnimatedEmojiHelper.stripMarkupToPlainText(
                    !TextUtils.isEmpty(t.examName) ? t.examName : "Exam");
            String numPart = !TextUtils.isEmpty(t.testNumber) ? (t.testNumber + " \u2022 ") : "";
            String sub = examLabel + " \u2022 " + numPart + t.questionCount + " Qs \u2022 "
                    + timeStr + " \u2022 " + t.providerDisplayLabel();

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
        items.add(UItem.asShadow("Tap a test for Detail Preview (questions, prompt, approve/reject). Long-press to multi-select."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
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
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestDetailFragment(t, examMap.get(t.examId), this::reload));
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return false;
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
                            reload();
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
                            reload();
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

    private static final class ReviewLoadBundle {
        final EveAdminRepository.ExamsCatalogData catalog;
        final List<EveAdminModels.FailedGenerationItem> failures;

        ReviewLoadBundle(EveAdminRepository.ExamsCatalogData catalog, List<EveAdminModels.FailedGenerationItem> failures) {
            this.catalog = catalog;
            this.failures = failures;
        }
    }
}
