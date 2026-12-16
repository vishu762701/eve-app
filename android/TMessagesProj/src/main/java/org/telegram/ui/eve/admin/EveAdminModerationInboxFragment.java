package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Unified Content Moderation Inbox merging flagged question reports and
 * student feedback messages with workflow statuses (New / In Progress / Resolved)
 * and one-tap admin replies.
 */
public class EveAdminModerationInboxFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER = 2;
    private static final int ID_RETRY = 101;
    private static final int ID_FIX_ALL_WITH_GEMINI = 102;
    private static final int BASE_ITEM_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;

    private List<EveAdminModels.ModerationInboxItem> items = Collections.emptyList();
    private final List<EveAdminModels.ModerationInboxItem> filtered = new ArrayList<>();
    private String statusFilter = "new";
    private String kindFilter = "all";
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
                "Moderation Inbox",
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
                            finishFragment();
                        } else if (id == MENU_FILTER) {
                            showFilterDialog();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search report, feedback or student", getResourceProvider(), q -> {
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
        if (destroyed) return;
        loading = items.isEmpty();
        errorText = "";
        if (loading) updateList();

        EveAdminRepository.ResultCallback<List<EveAdminModels.ModerationInboxItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.ModerationInboxItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.ModerationInboxItem> data) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        items = data != null ? data : Collections.emptyList();
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load moderation inbox.";
                        EveErrorReporter.reportAsyncFailure("EveAdminModerationInboxFragment", "reload", errorText, httpStatus);
                        if (!items.isEmpty()) {
                            BulletinFactory.of(EveAdminModerationInboxFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchModerationInbox(token, statusFilter, kindFilter)));
    }

    private void applyFilter() {
        filtered.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.ModerationInboxItem item : items) {
            if (!"all".equals(statusFilter) && !statusFilter.equalsIgnoreCase(item.status)) continue;
            if (!"all".equals(kindFilter) && !kindFilter.equalsIgnoreCase(item.kind)) continue;
            if (q.isEmpty()
                    || item.title.toLowerCase(Locale.US).contains(q)
                    || item.snippet.toLowerCase(Locale.US).contains(q)
                    || item.studentEmail.toLowerCase(Locale.US).contains(q)
                    || item.adminReply.toLowerCase(Locale.US).contains(q)) {
                filtered.add(item);
            }
        }
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(filtered.size() + " items • " + formatStatusLabel(statusFilter));
        }
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && items.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Moderation Inbox", errorText, this::reload);
            } else if (!loading && errorText.isEmpty() && filtered.isEmpty()) {
                boolean hasFilter = !"all".equals(statusFilter) || !"all".equals(kindFilter);
                chrome.showEmptyState(
                        "Moderation Inbox Clear",
                        "new".equals(statusFilter)
                                ? "No pending reports or student feedback right now."
                                : "No flagged reports or student feedback match this filter.",
                        StickerEmptyView.STICKER_TYPE_SEARCH,
                        hasFilter ? "Show All Items" : null,
                        hasFilter ? () -> {
                            statusFilter = "all";
                            kindFilter = "all";
                            reload();
                        } : null);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> list, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(list);
        if (!errorText.isEmpty()) {
            list.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Moderation Sync",
                    errorText,
                    "Retry"));
        }

        if (loading && items.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                list.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        int pendingReports = countPendingReports();
        if (pendingReports > 0) {
            list.add(CompactSettingCellFactory.of(
                    ID_FIX_ALL_WITH_GEMINI,
                    IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                    R.drawable.msg_bot,
                    "Fix All with Gemini",
                    pendingReports + (pendingReports == 1 ? " pending report" : " pending reports") + " • Copy triage command & open Gemini",
                    "Gemini"));
        }

        if (filtered.isEmpty()) {
            list.add(UItem.asHeader("Unified Moderation Inbox"));
            list.add(UItem.asShadow("No flagged reports or student feedback match this filter."));
            return;
        }

        for (int i = 0; i < filtered.size(); i++) {
            EveAdminModels.ModerationInboxItem item = filtered.get(i);
            boolean resolved = "resolved".equalsIgnoreCase(item.status);
            boolean inProgress = "in_progress".equalsIgnoreCase(item.status);
            IconBackgroundColors bg = resolved
                    ? IconBackgroundColors.GREEN
                    : (inProgress ? IconBackgroundColors.BLUE : IconBackgroundColors.ORANGE_DEEP);
            int iconRes = item.isReport() ? R.drawable.msg_report : R.drawable.settings_ask;

            list.add(CompactSettingCellFactory.of(
                    BASE_ITEM_ID + i,
                    bg.top, bg.bottom,
                    iconRes,
                    buildCompactTitle(item),
                    buildCompactSubtitle(item),
                    formatStatusLabel(item.status)));
        }
    }

    private int countPendingReports() {
        int count = 0;
        for (EveAdminModels.ModerationInboxItem item : items) {
            if (item != null && item.isReport() && !"resolved".equalsIgnoreCase(item.status)) {
                count++;
            }
        }
        return count;
    }

    private void triggerFixAllWithGemini() {
        String command = buildFixAllReportsGeminiPrompt(countPendingReports());
        AndroidUtilities.addToClipboard(command);
        BulletinFactory.of(this).createSimpleBulletin(
                R.raw.contact_check,
                "Gemini triage command copied — paste in Gemini chat").show();
        EveAdminExamPromptFragment.launchGeminiAppOrWeb(getParentActivity());
    }

    public static String buildFixAllReportsGeminiPrompt(int pendingReportCount) {
        StringBuilder cmd = new StringBuilder();
        cmd.append("Triage and fix all pending Eveapp student question reports");
        if (pendingReportCount > 0) {
            cmd.append(" (").append(pendingReportCount).append(" pending)");
        }
        cmd.append(" using EVE MCP.\n");
        cmd.append("1. Call eve_list_reports(status=\"pending\") to inspect all open reports and hydrated questions.\n");
        cmd.append("2. For valid content, answer-key, explanation, or translation errors, call eve_resolve_report(action=\"fix_and_resolve\", notifyStudent=true) with the corrected fields and a clear resolutionNote (or action=\"delete_question\" if unfixable); dismiss invalid/technical reports via action=\"dismiss\" with a polite reason.\n");
        cmd.append("3. Confirm student FCM notifications were sent (notifyStudent=true) and summarize all fixed, deleted, and dismissed reports.");
        return cmd.toString();
    }

    static String compactSingleLine(@Nullable String raw, int maxChars) {
        if (raw == null) return "";
        String normalized = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
                .replaceAll("\\s{2,}", " ").trim();
        if (maxChars <= 0 || normalized.length() <= maxChars) {
            return normalized;
        }
        if (maxChars == 1) {
            return "\u2026";
        }
        return normalized.substring(0, maxChars - 1).trim() + "\u2026";
    }

    public static String buildCompactTitle(@Nullable EveAdminModels.ModerationInboxItem item) {
        if (item == null) return "Moderation Item";
        String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(item.title);
        if (TextUtils.isEmpty(plainTitle)) {
            plainTitle = item.isReport() ? "Flagged Report" : "Feedback";
        }
        return compactSingleLine(plainTitle, 52);
    }

    public static String buildCompactSubtitle(@Nullable EveAdminModels.ModerationInboxItem item) {
        if (item == null) return "";
        String email = item.studentEmail != null ? item.studentEmail.trim() : "";
        String name = item.studentName != null ? item.studentName.trim() : "";
        String reporter;
        if (!name.isEmpty() && !"Student".equalsIgnoreCase(name) && !name.equalsIgnoreCase(email)) {
            reporter = compactSingleLine(name, 22);
        } else if (!email.isEmpty()) {
            reporter = compactSingleLine(email, 28);
        } else {
            reporter = item.isReport() ? "Report" : "Feedback";
        }

        String rawPreview = !TextUtils.isEmpty(item.snippet)
                ? item.snippet
                : (!TextUtils.isEmpty(item.comment) ? item.comment : item.reason);
        String cleanPreview = compactSingleLine(EveAnimatedEmojiHelper.stripMarkupToPlainText(rawPreview), 54);
        if (cleanPreview.isEmpty()) {
            return reporter;
        }
        return compactSingleLine(reporter + " \u2022 " + cleanPreview, 84);
    }

    private static String buildFullDetailMessage(EveAdminModels.ModerationInboxItem item) {
        StringBuilder msg = new StringBuilder();
        if (!TextUtils.isEmpty(item.studentEmail)) {
            msg.append("Reporter: ").append(item.studentEmail.trim());
        } else if (!TextUtils.isEmpty(item.studentName)) {
            msg.append("Reporter: ").append(item.studentName.trim());
        }
        if (!TextUtils.isEmpty(item.reason)) {
            if (msg.length() > 0) msg.append("\n");
            msg.append("Reason: ").append(item.reason.trim());
        }
        String primary = !TextUtils.isEmpty(item.snippet) ? item.snippet.trim() : "";
        String note = !TextUtils.isEmpty(item.comment) ? item.comment.trim() : "";
        if (!primary.isEmpty()) {
            if (msg.length() > 0) msg.append("\n\n");
            msg.append(primary);
        }
        if (!note.isEmpty() && !note.equals(primary)) {
            if (msg.length() > 0) msg.append("\n\n");
            msg.append("Student note: ").append(note);
        }
        return msg.toString();
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_FIX_ALL_WITH_GEMINI) {
            triggerFixAllWithGemini();
            return;
        }
        int idx = item.id - BASE_ITEM_ID;
        if (idx >= 0 && idx < filtered.size()) {
            showReplyAndStatusDialog(filtered.get(idx));
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || view == null) return false;
        int idx = item.id - BASE_ITEM_ID;
        if (idx < 0 || idx >= filtered.size()) return false;
        EveAdminModels.ModerationInboxItem target = filtered.get(idx);
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(R.drawable.ic_ab_reply, "Reply & Status", () -> showReplyAndStatusDialog(target));
        options.add(R.drawable.msg_recent, "Mark In Progress", () -> updateItem(target, "in_progress", null));
        options.add(R.drawable.ic_ab_done, "Mark Resolved", () -> updateItem(target, "resolved", null));
        if (target.isReport() && !TextUtils.isEmpty(target.questionId)) {
            options.add(R.drawable.msg_edit, "Fix Flagged Question", () -> {
                EveAdminModels.QuestionReportItem legacy = new EveAdminModels.QuestionReportItem(
                        target.id, target.questionId, target.examName, target.snippet,
                        target.reason, target.comment, target.studentEmail, target.status, target.timestamp);
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedQuestionFixFragment(legacy, this::reload));
            });
        }
        options.show();
        return true;
    }

    private void showReplyAndStatusDialog(EveAdminModels.ModerationInboxItem item) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(10), dp(20), dp(4));

        EditTextBoldCursor replyInput = new EditTextBoldCursor(activity);
        replyInput.setHint("Admin reply to student / resolution note");
        replyInput.setText(item.adminReply);
        replyInput.setMinLines(3);
        replyInput.setGravity(Gravity.TOP | Gravity.START);
        replyInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        replyInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        replyInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        container.addView(replyInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final String[] chosenStatus = new String[] { item.status };
        String[] statuses = new String[] { "New", "In Progress", "Resolved" };
        String[] vals = new String[] { "new", "in_progress", "resolved" };

        final AlertDialog[] modHolder = new AlertDialog[1];
        org.telegram.ui.Cells.TextSettingsCell statusCell = new org.telegram.ui.Cells.TextSettingsCell(activity, rp);
        statusCell.setText("Change Status (New / In Progress / Resolved)", false);
        statusCell.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        statusCell.setBackground(Theme.getSelectorDrawable(false));
        statusCell.setOnClickListener(v -> {
            String reply = replyInput.getText() != null ? replyInput.getText().toString().trim() : "";
            if (modHolder[0] != null) {
                modHolder[0].dismiss();
            }
            EveAdminDialogUi.showIconActionSheet(
                    this,
                    "Select Status",
                    statuses,
                    new int[] { R.drawable.msg_warning, R.drawable.msg_recent, R.drawable.msg_select },
                    which -> {
                        if (which >= 0 && which < vals.length) {
                            chosenStatus[0] = vals[which];
                            updateItem(item, chosenStatus[0], reply);
                        }
                    });
        });
        container.addView(statusCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle(item.isReport() ? "Moderate Flagged Report" : "Reply to Student Feedback");
        builder.setMessage(buildFullDetailMessage(item));
        builder.setView(container);
        builder.setPositiveButton("Save & Resolve", (d, w) -> {
            String reply = replyInput.getText() != null ? replyInput.getText().toString().trim() : "";
            updateItem(item, "resolved", reply);
        });
        if (item.isReport() && !TextUtils.isEmpty(item.questionId)) {
            builder.setNeutralButton("Fix Question", (d, w) -> {
                EveAdminModels.QuestionReportItem legacy = new EveAdminModels.QuestionReportItem(
                        item.id, item.questionId, item.examName, item.snippet,
                        item.reason, item.comment, item.studentEmail, item.status, item.timestamp);
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedQuestionFixFragment(legacy, this::reload));
            });
        }
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        modHolder[0] = dialog;
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(replyInput));
        showDialog(dialog);
    }

    private void updateItem(EveAdminModels.ModerationInboxItem item, String status, @Nullable String reply) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void unused) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminModerationInboxFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Moderation item updated").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminModerationInboxFragment.this)
                        .createErrorBulletin(message != null ? message : "Update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateModerationItem(token, item.kind, item.id, status, reply);
            repo.postSuccess(cb, null);
        });
    }

    private void showFilterDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        CharSequence[] labels = new CharSequence[] {
                "All Items", "Status: New", "Status: In Progress", "Status: Resolved",
                "Only Question Reports", "Only Student Feedback"
        };
        int[] icons = new int[] {
                R.drawable.msg_list, R.drawable.msg_warning, R.drawable.msg_recent, R.drawable.msg_select,
                R.drawable.msg_report, R.drawable.msg_discuss
        };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter Moderation Inbox",
                labels,
                icons,
                which -> {
                    switch (which) {
                        case 0:
                            statusFilter = "all";
                            kindFilter = "all";
                            break;
                        case 1:
                            statusFilter = "new";
                            break;
                        case 2:
                            statusFilter = "in_progress";
                            break;
                        case 3:
                            statusFilter = "resolved";
                            break;
                        case 4:
                            kindFilter = "report";
                            break;
                        case 5:
                            kindFilter = "feedback";
                            break;
                    }
                    reload();
                });
    }

    private static String formatStatusLabel(String status) {
        if ("in_progress".equalsIgnoreCase(status)) return "In Progress";
        if ("resolved".equalsIgnoreCase(status)) return "Resolved";
        if ("new".equalsIgnoreCase(status)) return "New";
        return "All";
    }

    /**
     * Compact 2-line (1 title + 1 subtitle) SettingCell wrapper that enforces single-line
     * ellipsization so multi-statement question snippets never expand rows into 10-line walls.
     */
    private static final class CompactSettingCellFactory extends UItem.UItemFactory<SettingsActivity.SettingCell> {
        static {
            setup(new CompactSettingCellFactory());
        }

        @Override
        public SettingsActivity.SettingCell createView(
                Context context,
                RecyclerListView listView,
                int currentAccount,
                int classGuid,
                Theme.ResourcesProvider resourcesProvider) {
            SettingsActivity.SettingCell cell = new SettingsActivity.SettingCell(context, resourcesProvider);
            for (int c = 0; c < cell.getChildCount(); c++) {
                View child = cell.getChildAt(c);
                if (child instanceof LinearLayout) {
                    LinearLayout textLayout = (LinearLayout) child;
                    for (int t = 0; t < textLayout.getChildCount(); t++) {
                        View tvView = textLayout.getChildAt(t);
                        if (tvView instanceof TextView) {
                            TextView tv = (TextView) tvView;
                            tv.setSingleLine(true);
                            tv.setMaxLines(1);
                            tv.setEllipsize(TextUtils.TruncateAt.END);
                        }
                    }
                }
            }
            return cell;
        }

        @Override
        public void bindView(
                View view,
                UItem item,
                boolean divider,
                UniversalAdapter adapter,
                UniversalRecyclerView listView) {
            int iconColorTop = (int) item.longValue;
            int iconColorBottom = (int) (item.longValue >>> 32);
            ((SettingsActivity.SettingCell) view).set(
                    iconColorTop,
                    iconColorBottom,
                    item.iconResId,
                    item.text,
                    item.subtext,
                    item.textValue);
        }

        static UItem of(
                int id,
                int iconColorTop,
                int iconColorBottom,
                int icon,
                CharSequence title,
                CharSequence subtitle,
                CharSequence value) {
            final UItem item = UItem.ofFactory(CompactSettingCellFactory.class);
            item.id = id;
            item.iconResId = icon;
            item.text = title;
            item.subtext = subtitle;
            item.textValue = value;
            item.longValue = ((long) iconColorBottom << 32) | (iconColorTop & 0xFFFFFFFFL);
            return item;
        }
    }
}
