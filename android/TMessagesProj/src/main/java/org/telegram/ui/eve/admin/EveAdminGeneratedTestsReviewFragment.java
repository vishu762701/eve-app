package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.HorizontalScrollView;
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
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.LayoutHelper;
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
    public static final int TAB_FAILED = 3;

    private static final int MENU_SEARCH = 1;
    private static final int ACTION_BULK_APPROVE = 10;
    private static final int ACTION_BULK_REJECT = 11;
    private static final int ID_RETRY = 101;
    private static final int BASE_TEST_ID = 1000;
    private static final int BASE_FAILED_ID = 5000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private ActionBarMenuItem searchItem;
    private ReviewTabsBar tabsBar;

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

    public EveAdminGeneratedTestsReviewFragment() {
        this(TAB_PENDING);
    }

    public EveAdminGeneratedTestsReviewFragment(int initialTab) {
        this.activeTab = Math.max(TAB_PENDING, Math.min(TAB_FAILED, initialTab));
    }

    public static int classifyReviewTab(@NonNull EveAdminModels.AdminGeneratedTestItem test) {
        if (test.isRejected()) return TAB_REJECTED;
        if (test.isLive()) return TAB_APPROVED;
        return TAB_PENDING;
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

        tabsBar = new ReviewTabsBar(context, getResourceProvider(), tab -> {
            if (activeTab != tab) {
                clearMultiSelect();
                activeTab = tab;
                applyFilter();
            }
        });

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
                        }
                    }
                },
                () -> {
                    if (tabsBar != null) tabsBar.updateColors();
                }
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            actionMode.addItem(ACTION_BULK_APPROVE, R.drawable.ic_ab_done, getResourceProvider());
            actionMode.addItem(ACTION_BULK_REJECT, R.drawable.msg_block, getResourceProvider());

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search test, exam or provider", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            View subView = simpleActionBar.getSubtitleTextView();
            if (subView != null) {
                subView.setOnClickListener(v -> {
                    if (!failedEntries.isEmpty() && activeTab != TAB_FAILED) {
                        clearMultiSelect();
                        activeTab = TAB_FAILED;
                        applyFilter();
                    }
                });
            }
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

    private void ingestData(
            @Nullable EveAdminRepository.ExamsCatalogData catalog,
            @Nullable List<EveAdminModels.FailedGenerationItem> serverFailures) {
        exams = catalog != null && catalog.exams != null ? catalog.exams : Collections.emptyList();
        allTests = catalog != null && catalog.generatedTests != null ? catalog.generatedTests : Collections.emptyList();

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

        failedEntries.clear();
        Set<String> seenFailedExams = new HashSet<>();
        if (serverFailures != null) {
            for (EveAdminModels.FailedGenerationItem f : serverFailures) {
                if (f == null) continue;
                failedEntries.add(f);
                seenFailedExams.add(f.examId);
            }
        }
        for (EveAdminModels.AdminExamItem ex : exams) {
            if (ex == null) continue;
            if (("failed".equalsIgnoreCase(ex.lastGenerationStatus) || !TextUtils.isEmpty(ex.lastGenerationError))
                    && !seenFailedExams.contains(ex.id)) {
                failedEntries.add(new EveAdminModels.FailedGenerationItem(
                        ex.id,
                        ex.id,
                        ex.examName,
                        !TextUtils.isEmpty(ex.lastGenerationError) ? ex.lastGenerationError : "Generation failed",
                        "exam_status",
                        ex.questionCount,
                        ex.lastGenerationTimeMs));
            }
        }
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
        return pendingTests.size() + " pending \u2022 " + failedEntries.size() + " gen errors";
    }

    private void applyFilter() {
        visibleTests.clear();
        visibleFailures.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";

        if (activeTab == TAB_FAILED) {
            for (EveAdminModels.FailedGenerationItem f : failedEntries) {
                String plainExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(f.examName).toLowerCase(Locale.US);
                if (q.isEmpty() || plainExam.contains(q) || f.errorMessage.toLowerCase(Locale.US).contains(q)) {
                    visibleFailures.add(f);
                }
            }
        } else {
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
        }
        if (tabsBar != null) {
            tabsBar.bindCounts(activeTab, pendingTests.size(), approvedTests.size(), rejectedTests.size(), failedEntries.size());
        }
        if (searchItem != null) {
            boolean hasAny = !allTests.isEmpty() || !failedEntries.isEmpty();
            searchItem.setVisibility(hasAny ? View.VISIBLE : View.GONE);
        }
        EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, "Test Review Queue", buildHeaderSubtitle());
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && allTests.isEmpty() && failedEntries.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Review Queue", errorText, this::reload);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asCustom(tabsBar));
        items.add(UItem.asShadow(null));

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

        if (activeTab == TAB_FAILED) {
            if (visibleFailures.isEmpty()) {
                items.add(UItem.asShadow(searchQuery.trim().isEmpty()
                        ? "No failed generations recorded."
                        : "No failures matched \"" + searchQuery.trim() + "\"."));
                return;
            }
            items.add(UItem.asHeader("Failed Generation Attempts (" + visibleFailures.size() + ")"));
            for (int i = 0; i < visibleFailures.size(); i++) {
                EveAdminModels.FailedGenerationItem f = visibleFailures.get(i);
                String timeText = f.timestampMs > 0L ? EveAdminUiChrome.formatDateTime(f.timestampMs) : "Recent";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_FAILED_ID + i,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_warning,
                        EveAnimatedEmojiHelper.decode(f.examName, null),
                        f.errorMessage + " \u2022 " + timeText,
                        "Retry"));
            }
            items.add(UItem.asShadow("Tap any failed exam above to retry generation or inspect its AI Prompt."));
            return;
        }

        if (visibleTests.isEmpty()) {
            String emptyMsg;
            if (!searchQuery.trim().isEmpty()) {
                emptyMsg = "No tests matched \"" + searchQuery.trim() + "\".";
            } else if (activeTab == TAB_PENDING) {
                emptyMsg = "Nothing is waiting for review.";
            } else if (activeTab == TAB_APPROVED) {
                emptyMsg = "No approved live tests yet.";
            } else {
                emptyMsg = "No rejected tests.";
            }
            items.add(UItem.asShadow(emptyMsg));
            return;
        }

        for (int i = 0; i < visibleTests.size(); i++) {
            EveAdminModels.AdminGeneratedTestItem t = visibleTests.get(i);
            boolean selected = selectedIds.contains(t.id);
            String badge;
            int badgeStyle;
            if (selected) {
                badge = "\u2713 Selected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            } else if (!TextUtils.isEmpty(t.validationError)) {
                badge = "Flagged";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else if (t.isLive()) {
                badge = "Live";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
            } else if (t.isRejected()) {
                badge = "Rejected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else {
                badge = "Pending";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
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
                            badgeStyle)));
        }
        items.add(UItem.asShadow("Tap a test for Detail Preview (questions, prompt, approve/reject). Long-press to multi-select."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id >= BASE_FAILED_ID) {
            int idx = item.id - BASE_FAILED_ID;
            if (idx >= 0 && idx < visibleFailures.size()) {
                showFailedActions(visibleFailures.get(idx));
            }
            return;
        }
        int idx = item.id - BASE_TEST_ID;
        if (idx >= 0 && idx < visibleTests.size()) {
            EveAdminModels.AdminGeneratedTestItem t = visibleTests.get(idx);
            if (!selectedIds.isEmpty()) {
                EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, t.id);
                updateList();
            } else {
                presentFragment(new EveAdminGeneratedTestDetailFragment(t, examMap.get(t.examId), this::reload));
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || activeTab == TAB_FAILED) return false;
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

    private void showFailedActions(@NonNull EveAdminModels.FailedGenerationItem f) {
        Activity act = getParentActivity();
        if (act == null) return;
        EveAdminModels.AdminExamItem ex = examMap.get(f.examId);
        String safeExam = EveAnimatedEmojiHelper.stripMarkupToPlainText(f.examName);
        String detailText = f.errorMessage + (f.timestampMs > 0L ? ("\n\nOccurred: " + EveAdminUiChrome.formatDateTime(f.timestampMs)) : "");
        if (ex == null) {
            showDialog(new AlertDialog.Builder(act, getResourceProvider())
                    .setTitle("Generation Error: " + safeExam)
                    .setMessage(detailText)
                    .setPositiveButton(LocaleController.getString(R.string.Close), null)
                    .create());
            return;
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Generation Error: " + safeExam + "\n" + detailText,
                new CharSequence[] { "Retry Generation", "Open AI Prompt", LocaleController.getString(R.string.Close) },
                new int[] { R.drawable.msg_retry, R.drawable.msg_edit, R.drawable.msg_close },
                which -> {
                    if (which == 0) {
                        retryFailedGeneration(ex);
                    } else if (which == 1) {
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPromptFragment(ex, exams, this::reload));
                    }
                });
    }

    private void retryFailedGeneration(@NonNull EveAdminModels.AdminExamItem ex) {
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Retrying AI generation...").show();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject res) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Generated draft! Check Pending tab.").show();
                activeTab = TAB_PENDING;
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                        .createErrorBulletin(message != null ? message : "Retry failed.").show();
                reload();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            String prompt = !TextUtils.isEmpty(ex.aiPrompt) ? ex.aiPrompt : ex.generationPrompt;
            repo.postSuccess(cb, repo.generateTestNow(token, ex.id, ex.questionCount, ex.testNumber, prompt, ex.aiLanguage, ex.aiDifficulty));
        });
    }

    private static final class ReviewLoadBundle {
        final EveAdminRepository.ExamsCatalogData catalog;
        final List<EveAdminModels.FailedGenerationItem> failures;

        ReviewLoadBundle(EveAdminRepository.ExamsCatalogData catalog, List<EveAdminModels.FailedGenerationItem> failures) {
            this.catalog = catalog;
            this.failures = failures;
        }
    }

    private static final class ReviewTabsBar extends LinearLayout {
        interface Delegate {
            void onTabSelected(int tab);
        }

        private final Theme.ResourcesProvider rp;
        private final TextView[] tabViews = new TextView[4];
        private int currentTab = TAB_PENDING;

        ReviewTabsBar(Context context, Theme.ResourcesProvider rp, Delegate delegate) {
            super(context);
            this.rp = rp;
            setOrientation(HORIZONTAL);
            setPadding(dp(12), dp(8), dp(12), dp(8));

            HorizontalScrollView scroller = new HorizontalScrollView(context);
            scroller.setHorizontalScrollBarEnabled(false);

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(HORIZONTAL);
            String[] titles = new String[] { "Pending", "Approved (live)", "Rejected", "Failed generation" };
            for (int i = 0; i < 4; i++) {
                final int tabIdx = i;
                TextView tv = new TextView(context);
                tv.setText(titles[i]);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                tv.setTypeface(AndroidUtilities.bold());
                tv.setPadding(dp(12), dp(7), dp(12), dp(7));
                tv.setOnClickListener(v -> delegate.onTabSelected(tabIdx));
                tabViews[i] = tv;
                row.addView(tv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            }
            scroller.addView(row);
            addView(scroller, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        void bindCounts(int activeTab, int pending, int approved, int rejected, int failed) {
            this.currentTab = activeTab;
            tabViews[TAB_PENDING].setText("Pending (" + pending + ")");
            tabViews[TAB_APPROVED].setText("Approved (" + approved + ")");
            tabViews[TAB_REJECTED].setText("Rejected (" + rejected + ")");
            tabViews[TAB_FAILED].setText("Failed (" + failed + ")");
            updateColors();
        }

        void updateColors() {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);

            for (int i = 0; i < 4; i++) {
                boolean active = (i == currentTab);
                int accent = (i == TAB_FAILED) ? red : blue;
                tabViews[i].setTextColor(active ? accent : text);
                tabViews[i].setBackground(Theme.createRoundRectDrawable(dp(12), active ? Theme.multAlpha(accent, 0.16f) : grayBg));
            }
        }
    }
}
