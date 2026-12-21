package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pack 7B / Pack 14: Issue-cycle grouped "Reported Questions" console with
 * native Telegram ViewPagerFixed + TabsView (Pending | Fixed | Dismissed),
 * Content/Technical filter, pagination, 3-reason dismiss flow, and Student Feedback shortcut.
 */
public class EveAdminFlaggedReportsFragment extends BaseFragment {

    private static final int PAGE_SIZE = 30;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 2;
    private static final int MENU_TYPE_FILTER = 3;
    private static final int MENU_FEEDBACK = 4;

    private static final int ID_RETRY = 101;
    private static final int ID_LOAD_MORE = 102;
    private static final int ID_FEEDBACK_ROW = 103;
    private static final int BASE_REPORT_ID = 1000;

    private static final String[] STATUS_KEYS = new String[]{"pending", "fixed", "dismissed"};
    private static final String[] STATUS_LABELS = new String[]{"Pending", "Fixed", "Dismissed"};

    private static final class TabState {
        List<EveAdminModels.QuestionReportItem> reports = new ArrayList<>();
        final List<EveAdminModels.QuestionReportItem> filtered = new ArrayList<>();
        @Nullable String nextCursor = null;
        boolean hasMore = false;
        boolean loadedOnce = false;
        boolean loading = true;
        boolean loadingMore = false;
        String errorText = "";
    }

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EveAdminUiChrome.PagerTabs pagerTabs;
    private final TabState[] tabStates = new TabState[]{new TabState(), new TabState(), new TabState()};
    private int statusTabIndex = 0;
    private String typeFilter = "all";
    private String searchQuery = "";
    private boolean destroyed = false;

    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(() -> reloadTab(statusTabIndex, true));
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> reloadTab(statusTabIndex, true));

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
        return pagerTabs != null ? pagerTabs.getActiveListView() : listView;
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
            if (invoked) simpleActionBar.closeSearchField();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Reported Questions",
                "Loading...",
                true,
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_TYPE_FILTER) {
                            showTypeFilterPicker();
                        } else if (id == MENU_FEEDBACK) {
                            EveAdminUiChrome.safePresentFragment(EveAdminFlaggedReportsFragment.this, new EveAdminFeedbackFragment());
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
                STATUS_LABELS,
                statusTabIndex,
                this::fillTabItems,
                (tabIdx, item, view, pos, x, y) -> {
                    statusTabIndex = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    onClick(item, view, pos, x, y);
                },
                null,
                tabIdx -> {
                    if (tabIdx == null || tabIdx < 0 || tabIdx >= STATUS_KEYS.length) return;
                    statusTabIndex = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    TabState state = tabStates[tabIdx];
                    if (!state.loadedOnce) {
                        reloadTab(tabIdx, true);
                    } else {
                        applyFilterForTab(tabIdx);
                        updateSubtitle();
                        updateList();
                    }
                }
        );
        listView = pagerTabs.getActiveListView();

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search exam, question or reason", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilterAllTabs();
            });
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.setContentDescription("More options");
            moreItem.addSubItem(MENU_TYPE_FILTER, R.drawable.msg_folders, "Filter: Content / Technical");
            moreItem.addSubItem(MENU_FEEDBACK, R.drawable.msg_discussion, "Student Feedback");
        }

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

    private void reload(boolean reset) {
        reloadTab(statusTabIndex, reset);
    }

    private void reloadTab(int tabIndex, boolean reset) {
        if (destroyed || tabIndex < 0 || tabIndex >= STATUS_KEYS.length) return;
        final TabState state = tabStates[tabIndex];
        if (reset) {
            state.loading = state.reports.isEmpty();
            state.loadingMore = false;
            state.nextCursor = null;
            state.hasMore = false;
            state.errorText = "";
        } else {
            if (state.loadingMore || !state.hasMore || TextUtils.isEmpty(state.nextCursor)) return;
            state.loadingMore = true;
        }
        updateList();

        final String reqStatus = STATUS_KEYS[tabIndex];
        final String reqType = typeFilter;
        final String reqCursor = reset ? null : state.nextCursor;

        EveAdminRepository.ResultCallback<EveAdminModels.ReportGroupPage> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.ReportGroupPage>() {
                    @Override
                    public void onSuccess(EveAdminModels.ReportGroupPage page) {
                        if (destroyed) return;
                        state.loading = false;
                        state.loadingMore = false;
                        state.loadedOnce = true;
                        state.errorText = "";
                        autoSync.markSynced();
                        List<EveAdminModels.QuestionReportItem> incoming = page != null ? page.items : Collections.emptyList();
                        if (reset) {
                            state.reports = new ArrayList<>(incoming);
                        } else {
                            Set<String> seen = new LinkedHashSet<>();
                            for (EveAdminModels.QuestionReportItem r : state.reports) {
                                seen.add(!r.groupKey.isEmpty() ? r.groupKey : r.id);
                            }
                            for (EveAdminModels.QuestionReportItem r : incoming) {
                                String k = !r.groupKey.isEmpty() ? r.groupKey : r.id;
                                if (seen.add(k)) state.reports.add(r);
                            }
                        }
                        state.nextCursor = page != null ? page.nextCursor : null;
                        state.hasMore = page != null && page.hasMore && !TextUtils.isEmpty(state.nextCursor);
                        applyFilterForTab(tabIndex);
                        if (tabIndex == statusTabIndex) {
                            updateSubtitle();
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        state.loading = false;
                        state.loadingMore = false;
                        state.loadedOnce = true;
                        autoSync.markSynced();
                        state.errorText = message != null ? message : "Unable to load reported questions.";
                        EveErrorReporter.reportAsyncFailure("EveAdminFlaggedReportsFragment", "loadReports", state.errorText, httpStatus);
                        if (!state.reports.isEmpty() && tabIndex == statusTabIndex) {
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this).createErrorBulletin(state.errorText).show();
                        }
                        if (tabIndex == statusTabIndex) {
                            updateSubtitle();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(
                cb,
                repo.fetchReportedGroups(token, reqStatus, reqType, PAGE_SIZE, reqCursor)));
    }

    private void applyFilterAllTabs() {
        for (int i = 0; i < tabStates.length; i++) {
            applyFilterForTab(i);
        }
        updateSubtitle();
        updateList();
    }

    private void applyFilterForTab(int tabIndex) {
        if (tabIndex < 0 || tabIndex >= tabStates.length) return;
        TabState state = tabStates[tabIndex];
        state.filtered.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.QuestionReportItem r : state.reports) {
            if (q.isEmpty()
                    || r.examName.toLowerCase(Locale.US).contains(q)
                    || r.reason.toLowerCase(Locale.US).contains(q)
                    || r.reasonCountsSummary.toLowerCase(Locale.US).contains(q)
                    || r.questionText.toLowerCase(Locale.US).contains(q)) {
                state.filtered.add(r);
            }
        }
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        TabState activeState = tabStates[statusTabIndex];
        String typeSuffix = "all".equals(typeFilter) ? "" : (" \u2022 " + ("content".equals(typeFilter) ? "Content" : "Technical"));
        simpleActionBar.setSubtitle(activeState.filtered.size() + (activeState.hasMore ? "+" : "") + " " + STATUS_LABELS[statusTabIndex].toLowerCase(Locale.US) + " group(s)" + typeSuffix);
    }

    private void updateList() {
        if (pagerTabs != null) {
            listView = pagerTabs.getActiveListView();
            pagerTabs.updateAll(EveAdminUiChrome.shouldAnimateListUpdates(this));
            for (int tab = 0; tab < tabStates.length; tab++) {
                TabState state = tabStates[tab];
                if (!state.loading && state.reports.isEmpty() && !state.errorText.isEmpty()) {
                    final int retryTab = tab;
                    pagerTabs.showEmptyState(tab, "Couldn't Load Reports", state.errorText,
                            StickerEmptyView.STICKER_TYPE_NO_CONTACTS, "Retry", () -> reloadTab(retryTab, true));
                } else if (!state.loading && state.loadedOnce && state.filtered.isEmpty()) {
                    boolean hasQuery = searchQuery != null && !searchQuery.trim().isEmpty();
                    String title = hasQuery ? "No Matching Reports" : ("No " + STATUS_LABELS[tab] + " Reports");
                    String sub = hasQuery
                            ? ("No reports matched \"" + searchQuery.trim() + "\".")
                            : ("No " + STATUS_LABELS[tab].toLowerCase(Locale.US) + " question report groups.");
                    pagerTabs.showEmptyState(
                            tab,
                            title,
                            sub,
                            hasQuery ? StickerEmptyView.STICKER_TYPE_SEARCH : StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                            hasQuery ? null : "Student Feedback",
                            hasQuery ? null : () -> EveAdminUiChrome.safePresentFragment(this, new EveAdminFeedbackFragment()));
                } else {
                    pagerTabs.hideEmptyState(tab);
                }
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillTabItems(statusTabIndex, items, adapter);
    }

    private void fillTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        if (tabIndex < 0 || tabIndex >= tabStates.length) return;
        TabState state = tabStates[tabIndex];
        items.add(UItem.asSpace(org.telegram.messenger.AndroidUtilities.dp(8)));

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FEEDBACK_ROW,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_discussion,
                "Student Feedback",
                "View general feedback & support messages separately",
                "Open"));
        items.add(UItem.asShadow(null));

        if (!state.errorText.isEmpty() && !state.reports.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Reports",
                    state.errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (state.loading && state.reports.isEmpty()) {
            for (int i = 0; i < 5; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader(STATUS_LABELS[tabIndex] + " Issue Groups (" + state.filtered.size() + ")"));
        if (state.filtered.isEmpty()) {
            items.add(UItem.asShadow("No " + STATUS_LABELS[tabIndex].toLowerCase(Locale.US) + " question report groups."));
            return;
        }

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < state.filtered.size(); i++) {
            EveAdminModels.QuestionReportItem r = state.filtered.get(i);
            boolean isTech = "technical".equalsIgnoreCase(r.reportType);
            IconBackgroundColors bg = r.isReopened
                    ? IconBackgroundColors.ORANGE_DEEP
                    : (isTech ? IconBackgroundColors.BLUE_ALT : IconBackgroundColors.RED);
            if ("fixed".equalsIgnoreCase(r.status)) bg = IconBackgroundColors.GREEN;
            else if ("dismissed".equalsIgnoreCase(r.status)) bg = IconBackgroundColors.GRAY;

            String examTitle = !TextUtils.isEmpty(r.examName) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(r.examName) : "Question";
            String title = (r.isReopened ? "[Reopened] " : "") + examTitle + " \u2022 " + (isTech ? "Technical" : "Content");
            String breakup = !TextUtils.isEmpty(r.reasonCountsSummary) ? r.reasonCountsSummary : r.reason;
            String qPreview = !TextUtils.isEmpty(r.questionText)
                    ? (r.questionText.length() > 72 ? r.questionText.substring(0, 69) + "..." : r.questionText)
                    : r.questionId;
            String sub = breakup + "\n" + qPreview;
            String badge = buildAgeBadge(r, nowMs);

            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_REPORT_ID + i,
                    bg.top, bg.bottom,
                    isTech ? R.drawable.msg_settings : R.drawable.msg_warning,
                    title,
                    sub,
                    badge));
        }

        if (state.hasMore) {
            items.add(UItem.asButton(ID_LOAD_MORE, R.drawable.msg_download, state.loadingMore ? "Loading..." : "Load More Groups").accent());
        }
        items.add(UItem.asShadow("Reports are grouped by question, type (Content/Technical), and issue cycle."));
    }

    private static String buildAgeBadge(EveAdminModels.QuestionReportItem r, long nowMs) {
        if ("pending".equalsIgnoreCase(r.status)) {
            long ageMs = Math.max(0L, nowMs - r.oldestPendingAt);
            long days = ageMs / 86_400_000L;
            String age = days > 0 ? ("Oldest: " + days + "d") : ("Oldest: " + Math.max(1L, ageMs / 3_600_000L) + "h");
            return r.distinctReporters + " \u2022 " + age;
        }
        if ("dismissed".equalsIgnoreCase(r.status) && !TextUtils.isEmpty(r.dismissReason)) {
            if ("verified_correct".equals(r.dismissReason)) return "Verified";
            if ("already_fixed".equals(r.dismissReason)) return "Already fixed";
            if ("unclear_report".equals(r.dismissReason)) return "Unclear";
        }
        return r.resolvedAt > 0 ? EveAdminUiChrome.formatDate(r.resolvedAt) : r.status;
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reloadTab(statusTabIndex, true);
            return;
        }
        if (item.id == ID_FEEDBACK_ROW) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminFeedbackFragment());
            return;
        }
        if (item.id == ID_LOAD_MORE) {
            reloadTab(statusTabIndex, false);
            return;
        }
        TabState state = tabStates[statusTabIndex];
        int idx = item.id - BASE_REPORT_ID;
        if (idx >= 0 && idx < state.filtered.size()) {
            EveAdminModels.QuestionReportItem r = state.filtered.get(idx);
            if ("pending".equalsIgnoreCase(r.status)) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedQuestionFixFragment(r, () -> reloadTab(statusTabIndex, true)));
            } else {
                showResolvedGroupDetail(r);
            }
        }
    }

    private void showResolvedGroupDetail(EveAdminModels.QuestionReportItem r) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        StringBuilder msg = new StringBuilder();
        msg.append("Status: ").append(r.status.toUpperCase(Locale.US));
        msg.append("\nType: ").append(r.reportType);
        msg.append("\nCycle: #").append(r.reportCycleId).append(r.isReopened ? " (Reopened)" : "");
        msg.append("\nReporters: ").append(r.distinctReporters).append(" (").append(r.totalReports).append(" total)");
        if (!TextUtils.isEmpty(r.dismissReason)) msg.append("\nReason: ").append(r.dismissReason);
        if (!TextUtils.isEmpty(r.resolutionNote)) msg.append("\nNote: ").append(r.resolutionNote);
        if (!TextUtils.isEmpty(r.reasonCountsSummary)) msg.append("\nBreakdown: ").append(r.reasonCountsSummary);
        if (r.resolvedAt > 0) msg.append("\nResolved: ").append(EveAdminUiChrome.formatDateTime(r.resolvedAt));
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle(!TextUtils.isEmpty(r.examName) ? r.examName : "Report Group")
                .setMessage(msg.toString())
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private void showTypeFilterPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String[] labels = new String[]{"All Types", "Content Issues", "Technical Issues"};
        String[] values = new String[]{"all", "content", "technical"};
        CharSequence[] display = new CharSequence[labels.length];
        for (int i = 0; i < values.length; i++) {
            display[i] = (values[i].equals(typeFilter) ? "\u2713 " : "") + labels[i];
        }
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Report Type")
                .setItems(display, (d, which) -> {
                    if (which >= 0 && which < values.length && !values[which].equals(typeFilter)) {
                        typeFilter = values[which];
                        for (TabState ts : tabStates) {
                            ts.loadedOnce = false;
                            ts.reports.clear();
                            ts.filtered.clear();
                        }
                        reloadTab(statusTabIndex, true);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }
}
