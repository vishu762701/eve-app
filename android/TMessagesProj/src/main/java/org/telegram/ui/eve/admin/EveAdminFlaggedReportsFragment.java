package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Edge-to-Edge Flagged Question Reports inbox replacing AlertDialog report lists.
 */
public class EveAdminFlaggedReportsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 2;
    private static final int MENU_FILTER = 1;
    private static final int ACTION_BULK_DISMISS = 10;
    private static final int ACTION_BULK_DELETE = 11;

    private static final int ID_RETRY = 101;
    private static final int ID_MODERATION_INBOX = 102;
    private static final int BASE_REPORT_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private List<EveAdminModels.QuestionReportItem> reports = Collections.emptyList();
    private final List<EveAdminModels.QuestionReportItem> filteredReports = new ArrayList<>();
    private final HashSet<String> selectedIds = new HashSet<>();
    private String statusFilter = "ALL";
    private String searchQuery = "";
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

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

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Flagged Questions",
                "Loading...",
                false,
                false,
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
                        } else if (id == MENU_FILTER) {
                            showFilterPicker();
                        } else if (id == ACTION_BULK_DISMISS) {
                            confirmBulkDismissReports();
                        } else if (id == ACTION_BULK_DELETE) {
                            confirmBulkDeleteReports();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            actionMode.addItem(ACTION_BULK_DISMISS, R.drawable.ic_ab_done, getResourceProvider());
            actionMode.addItem(ACTION_BULK_DELETE, R.drawable.msg_delete, getResourceProvider());
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search exam, reason or student", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            menu.addItem(MENU_FILTER, R.drawable.msg_select, getResourceProvider());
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

    private void reload() {
        loading = reports.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<List<EveAdminModels.QuestionReportItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.QuestionReportItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.QuestionReportItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        reports = data != null ? data : Collections.emptyList();
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load flagged reports.";
                        EveErrorReporter.reportAsyncFailure("EveAdminFlaggedReportsFragment", "loadReports", errorText, httpStatus);
                        if (!reports.isEmpty()) {
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchReports(token, null)));
    }

    private void applyFilter() {
        filteredReports.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.QuestionReportItem r : reports) {
            String st = r.status.toUpperCase(Locale.US);
            boolean statusMatch = "ALL".equals(statusFilter)
                    || ("PENDING".equals(statusFilter) && !"DISMISSED".equals(st))
                    || ("DISMISSED".equals(statusFilter) && "DISMISSED".equals(st));
            if (!statusMatch) continue;
            if (q.isEmpty()
                    || r.examName.toLowerCase(Locale.US).contains(q)
                    || r.reason.toLowerCase(Locale.US).contains(q)
                    || r.questionText.toLowerCase(Locale.US).contains(q)
                    || r.studentEmail.toLowerCase(Locale.US).contains(q)) {
                filteredReports.add(r);
            }
        }
        updateSubtitle();
        updateList();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && reports.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else if ("ALL".equals(statusFilter)) {
            simpleActionBar.setSubtitle(filteredReports.size() + " report(s)");
        } else {
            simpleActionBar.setSubtitle(filteredReports.size() + " " + statusFilter.toLowerCase(Locale.US));
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && reports.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Flagged Questions", errorText, this::reload);
            } else if (!loading && errorText.isEmpty() && filteredReports.isEmpty()) {
                chrome.showEmptyState(
                        "No Flagged Reports",
                        "No flagged question reports in this view.",
                        StickerEmptyView.STICKER_TYPE_SEARCH,
                        "Moderation Inbox",
                        () -> EveAdminUiChrome.safePresentFragment(this, new EveAdminModerationInboxFragment()));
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
                    "Retry Loading Reports",
                    errorText,
                    "Retry"));
        }

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_MODERATION_INBOX,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_discuss,
                "Open Unified Moderation Inbox",
                "View reports + student feedback with New/In Progress/Resolved",
                null));

        if (loading && reports.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredReports.isEmpty()) {
            items.add(UItem.asHeader("Flagged Questions"));
            items.add(UItem.asShadow("No flagged question reports in this view."));
            return;
        }

        for (int i = 0; i < filteredReports.size(); i++) {
            EveAdminModels.QuestionReportItem r = filteredReports.get(i);
            boolean selected = selectedIds.contains(r.id);
            boolean dismissed = "dismissed".equalsIgnoreCase(r.status);
            IconBackgroundColors badge = selected
                    ? IconBackgroundColors.BLUE
                    : (dismissed ? IconBackgroundColors.GREEN : IconBackgroundColors.ORANGE_DEEP);
            String examLabel = !TextUtils.isEmpty(r.examName) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(r.examName) : "Exam";
            String title = (selected ? "\u2713 " : "") + examLabel + " • " + r.reason;
            String sub = (!TextUtils.isEmpty(r.questionText) ? r.questionText : "No question snippet")
                    + (!TextUtils.isEmpty(r.studentEmail) ? (" • " + r.studentEmail) : "");

            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_REPORT_ID + i,
                    badge.top, badge.bottom,
                    selected ? R.drawable.ic_ab_done : (dismissed ? R.drawable.ic_ab_done : R.drawable.msg_report),
                    title,
                    sub,
                    selected ? "Selected" : (dismissed ? "Dismissed" : "Pending")));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_MODERATION_INBOX) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminModerationInboxFragment());
            return;
        }
        int idx = item.id - BASE_REPORT_ID;
        if (idx >= 0 && idx < filteredReports.size()) {
            EveAdminModels.QuestionReportItem r = filteredReports.get(idx);
            if (!selectedIds.isEmpty()) {
                EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, r.id);
                updateList();
            } else {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedQuestionFixFragment(r, EveAdminFlaggedReportsFragment.this::reload));
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || view == null) return false;
        int idx = item.id - BASE_REPORT_ID;
        if (idx < 0 || idx >= filteredReports.size()) return false;
        EveAdminModels.QuestionReportItem r = filteredReports.get(idx);
        if (!selectedIds.isEmpty()) {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, r.id);
            updateList();
            return true;
        }
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(R.drawable.msg_select, "Select Multiple", () -> {
            EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, r.id);
            updateList();
        });
        options.add(R.drawable.msg_edit, "Fix Question", () ->
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedQuestionFixFragment(r, this::reload)));
        options.add(R.drawable.msg_info, "Inspect Report", () -> showReportDetail(r));
        if (!"dismissed".equalsIgnoreCase(r.status)) {
            options.add(R.drawable.ic_ab_done, "Dismiss Report", () -> dismissReport(r));
        }
        options.add(R.drawable.msg_delete, "Delete Report", true, () -> confirmDeleteReport(r));
        options.show();
        return true;
    }

    private void clearMultiSelect() {
        selectedIds.clear();
        EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        updateList();
    }

    private void confirmBulkDismissReports() {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Dismiss " + ids.size() + " Reports?")
                .setMessage("Mark the selected pending reports as dismissed?")
                .setPositiveButton("Dismiss All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Dismissed " + ids.size() + " report(s)").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk dismiss failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.bulkDismissReports(token, ids);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void confirmBulkDeleteReports() {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Delete " + ids.size() + " Reports?")
                .setMessage("Permanently remove the selected reports? This is audit logged.")
                .setPositiveButton("Delete All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Deleted " + count + " report(s)").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk delete failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.bulkDeleteReports(token, ids)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void showFilterPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        CharSequence[] labels = new CharSequence[] { "All Reports", "Pending Only", "Dismissed Only" };
        String[] vals = new String[] { "ALL", "PENDING", "DISMISSED" };
        int[] icons = new int[] { R.drawable.msg_list, R.drawable.msg_report, R.drawable.msg_select };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter Reports",
                labels,
                icons,
                which -> {
                    statusFilter = vals[which];
                    applyFilter();
                });
    }

    private void showReportDetail(EveAdminModels.QuestionReportItem r) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String msg = "Exam: " + (!TextUtils.isEmpty(r.examName) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(r.examName) : "-")
                + "\nReason: " + r.reason
                + "\nStatus: " + r.status
                + "\nReporter: " + (!TextUtils.isEmpty(r.studentEmail) ? r.studentEmail : "-")
                + "\nReported: " + EveAdminUiChrome.formatDateTime(r.timestamp)
                + "\n\nQuestion:\n" + (!TextUtils.isEmpty(r.questionText) ? r.questionText : "-")
                + (!TextUtils.isEmpty(r.comment) ? "\n\nStudent Comment:\n" + r.comment : "");

        Theme.ResourcesProvider rp = getResourceProvider();
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle("Flagged Question");
        builder.setMessage(msg);
        if (!"dismissed".equalsIgnoreCase(r.status)) {
            builder.setPositiveButton("Dismiss", (d, w) -> dismissReport(r));
            builder.setNegativeButton(LocaleController.getString(R.string.Close), null);
        } else {
            builder.setPositiveButton(LocaleController.getString(R.string.Close), null);
            builder.setNegativeButton(LocaleController.getString(R.string.Delete), (d, w) -> confirmDeleteReport(r));
            builder.makeRed(AlertDialog.BUTTON_NEGATIVE);
        }
        showDialog(builder.create());
    }

    private void dismissReport(EveAdminModels.QuestionReportItem r) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                repo.invalidateCache();
                BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Report dismissed").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                        .createErrorBulletin(message != null ? message : "Dismiss failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.dismissReport(token, r.id);
            repo.postSuccess(cb, null);
        });
    }

    private void confirmDeleteReport(EveAdminModels.QuestionReportItem r) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle("Delete Report");
        builder.setMessage("Permanently remove this flagged question report?");
        builder.setPositiveButton("Delete", (d, w) -> {
            EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                @Override
                public void onSuccess(Void data) {
                    if (destroyed) return;
                    repo.invalidateCache();
                    BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                            .createSimpleBulletin(R.raw.info, "Report deleted").show();
                    reload();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    BulletinFactory.of(EveAdminFlaggedReportsFragment.this)
                            .createErrorBulletin(message != null ? message : "Delete failed.").show();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                repo.deleteReport(token, r.id);
                repo.postSuccess(cb, null);
            });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
