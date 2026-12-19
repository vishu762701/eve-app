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
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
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
 * Pack 7B: Issue-cycle grouped "Reported Questions" console with
 * Pending | Fixed | Dismissed tabs, Content/Technical filter, pagination,
 * 3-reason dismiss flow, and direct Student Feedback shortcut.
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

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private List<EveAdminModels.QuestionReportItem> reports = new ArrayList<>();
    private final List<EveAdminModels.QuestionReportItem> filteredReports = new ArrayList<>();
    private int statusTabIndex = 0;
    private String typeFilter = "all";
    private String searchQuery = "";
    @Nullable private String nextCursor = null;
    private boolean hasMore = false;
    private boolean loading = true;
    private boolean loadingMore = false;
    private boolean destroyed = false;
    private String errorText = "";

    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(() -> reload(true));
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> reload(true));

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
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search exam, question or reason", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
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
        if (destroyed) return;
        if (reset) {
            loading = true;
            loadingMore = false;
            nextCursor = null;
            hasMore = false;
            errorText = "";
        } else {
            if (loadingMore || !hasMore || TextUtils.isEmpty(nextCursor)) return;
            loadingMore = true;
        }
        updateList();

        final String reqStatus = STATUS_KEYS[statusTabIndex];
        final String reqType = typeFilter;
        final String reqCursor = reset ? null : nextCursor;

        EveAdminRepository.ResultCallback<EveAdminModels.ReportGroupPage> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.ReportGroupPage>() {
                    @Override
                    public void onSuccess(EveAdminModels.ReportGroupPage page) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        errorText = "";
                        autoSync.markSynced();
                        List<EveAdminModels.QuestionReportItem> incoming = page != null ? page.items : Collections.emptyList();
                        if (reset) {
                            reports = new ArrayList<>(incoming);
                        } else {
                            Set<String> seen = new LinkedHashSet<>();
                            for (EveAdminModels.QuestionReportItem r : reports) {
                                seen.add(!r.groupKey.isEmpty() ? r.groupKey : r.id);
                            }
                            for (EveAdminModels.QuestionReportItem r : incoming) {
                                String k = !r.groupKey.isEmpty() ? r.groupKey : r.id;
                                if (seen.add(k)) reports.add(r);
                            }
                        }
                        nextCursor = page != null ? page.nextCursor : null;
                        hasMore = page != null && page.hasMore && !TextUtils.isEmpty(nextCursor);
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load reported questions.";
                        EveErrorReporter.reportAsyncFailure("EveAdminFlaggedReportsFragment", "loadReports", errorText, httpStatus);
                        if (!reports.isEmpty()) {
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(
                cb,
                repo.fetchReportedGroups(token, reqStatus, reqType, PAGE_SIZE, reqCursor)));
    }

    private void applyFilter() {
        filteredReports.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.QuestionReportItem r : reports) {
            if (q.isEmpty()
                    || r.examName.toLowerCase(Locale.US).contains(q)
                    || r.reason.toLowerCase(Locale.US).contains(q)
                    || r.reasonCountsSummary.toLowerCase(Locale.US).contains(q)
                    || r.questionText.toLowerCase(Locale.US).contains(q)) {
                filteredReports.add(r);
            }
        }
        updateSubtitle();
        updateList();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        String typeSuffix = "all".equals(typeFilter) ? "" : (" • " + ("content".equals(typeFilter) ? "Content" : "Technical"));
        simpleActionBar.setSubtitle(filteredReports.size() + (hasMore ? "+" : "") + " " + STATUS_LABELS[statusTabIndex].toLowerCase(Locale.US) + " group(s)" + typeSuffix);
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && reports.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Reports", errorText, () -> reload(true));
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asSlideView(STATUS_LABELS, statusTabIndex, idx -> {
            if (idx != null && idx >= 0 && idx < STATUS_KEYS.length && idx != statusTabIndex) {
                statusTabIndex = idx;
                reports.clear();
                filteredReports.clear();
                reload(true);
            }
        }));

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FEEDBACK_ROW,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_discussion,
                "Student Feedback",
                "View general feedback & support messages separately",
                "Open"));
        items.add(UItem.asShadow(null));

        if (!errorText.isEmpty() && !reports.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Reports",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && reports.isEmpty()) {
            for (int i = 0; i < 5; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader(STATUS_LABELS[statusTabIndex] + " Issue Groups (" + filteredReports.size() + ")"));
        if (filteredReports.isEmpty()) {
            items.add(UItem.asShadow("No " + STATUS_LABELS[statusTabIndex].toLowerCase(Locale.US) + " question report groups."));
            return;
        }

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < filteredReports.size(); i++) {
            EveAdminModels.QuestionReportItem r = filteredReports.get(i);
            boolean isTech = "technical".equalsIgnoreCase(r.reportType);
            IconBackgroundColors bg = r.isReopened
                    ? IconBackgroundColors.ORANGE_DEEP
                    : (isTech ? IconBackgroundColors.BLUE_ALT : IconBackgroundColors.RED);
            if ("fixed".equalsIgnoreCase(r.status)) bg = IconBackgroundColors.GREEN;
            else if ("dismissed".equalsIgnoreCase(r.status)) bg = IconBackgroundColors.GRAY;

            String examTitle = !TextUtils.isEmpty(r.examName) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(r.examName) : "Question";
            String title = (r.isReopened ? "[Reopened] " : "") + examTitle + " • " + (isTech ? "Technical" : "Content");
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

        if (hasMore) {
            items.add(UItem.asButton(ID_LOAD_MORE, R.drawable.msg_download, loadingMore ? "Loading..." : "Load More Groups").accent());
        }
        items.add(UItem.asShadow("Reports are grouped by question, type (Content/Technical), and issue cycle."));
    }

    private static String buildAgeBadge(EveAdminModels.QuestionReportItem r, long nowMs) {
        if ("pending".equalsIgnoreCase(r.status)) {
            long ageMs = Math.max(0L, nowMs - r.oldestPendingAt);
            long days = ageMs / 86_400_000L;
            String age = days > 0 ? ("Oldest: " + days + "d") : ("Oldest: " + Math.max(1L, ageMs / 3_600_000L) + "h");
            return r.distinctReporters + " • " + age;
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
            reload(true);
            return;
        }
        if (item.id == ID_FEEDBACK_ROW) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminFeedbackFragment());
            return;
        }
        if (item.id == ID_LOAD_MORE) {
            reload(false);
            return;
        }
        int idx = item.id - BASE_REPORT_ID;
        if (idx >= 0 && idx < filteredReports.size()) {
            EveAdminModels.QuestionReportItem r = filteredReports.get(idx);
            if ("pending".equalsIgnoreCase(r.status)) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedQuestionFixFragment(r, () -> reload(true)));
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
            display[i] = (values[i].equals(typeFilter) ? "✓ " : "") + labels[i];
        }
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Report Type")
                .setItems(display, (d, which) -> {
                    if (which >= 0 && which < values.length && !values[which].equals(typeFilter)) {
                        typeFilter = values[which];
                        reload(true);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }
}
