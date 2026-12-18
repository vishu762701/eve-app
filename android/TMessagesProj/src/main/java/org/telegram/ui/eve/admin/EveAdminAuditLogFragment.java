package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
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
import java.util.regex.Pattern;

/**
 * Categorized Telegram Settings-style Audit Log viewer with human-readable summaries
 * and Owner-only log clearing.
 */
public class EveAdminAuditLogFragment extends BaseFragment {

    public static final String CAT_EXAMS = "exams";
    public static final String CAT_STUDENTS = "students";
    public static final String CAT_CONTENT = "content";
    public static final String CAT_SYSTEM = "system";
    public static final String CAT_CONFIG = "config";
    public static final String CAT_ALL = "all";

    private static final int MENU_SEARCH = 1;
    private static final int MENU_CLEAR = 2;
    private static final int MENU_ADMIN_FILTER = 3;
    private static final int MENU_EXPORT = 4;
    private static final int MENU_MORE = 5;

    private static final int ID_RETRY = 101;
    private static final int ID_CAT_EXAMS = 201;
    private static final int ID_CAT_STUDENTS = 202;
    private static final int ID_CAT_CONTENT = 203;
    private static final int ID_CAT_SYSTEM = 204;
    private static final int ID_CAT_ALL = 205;
    private static final int BASE_LOG_ID = 1000;

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "'?[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}'?");

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final boolean configChangesOnly;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private ActionBarMenuSubItem clearItem;
    private boolean loading = true;
    private boolean destroyed = false;
    private boolean isOwner = false;
    private String errorText = "";
    private String searchQuery = "";
    @Nullable
    private final String targetUserId;
    @Nullable
    private final String targetUserLabel;
    @Nullable
    private String selectedCategory = null;
    @Nullable
    private String selectedAdminEmail = null;
    private List<EveAdminModels.AuditLogEntry> entries = Collections.emptyList();
    private final List<EveAdminModels.AuditLogEntry> filteredEntries = new ArrayList<>();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminAuditLogFragment() {
        this(false);
    }

    public EveAdminAuditLogFragment(boolean configChangesOnly) {
        this(configChangesOnly, null, null);
    }

    public EveAdminAuditLogFragment(@Nullable String targetUserId, @Nullable String targetUserLabel) {
        this(false, targetUserId, targetUserLabel);
    }

    private EveAdminAuditLogFragment(boolean configChangesOnly, @Nullable String targetUserId, @Nullable String targetUserLabel) {
        this.configChangesOnly = configChangesOnly;
        this.targetUserId = targetUserId != null && !targetUserId.trim().isEmpty() ? targetUserId.trim() : null;
        this.targetUserLabel = targetUserLabel != null && !targetUserLabel.trim().isEmpty() ? targetUserLabel.trim() : this.targetUserId;
        if (configChangesOnly) {
            this.selectedCategory = CAT_CONFIG;
        }
    }

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null && cached.adminProfile != null) {
            isOwner = cached.adminProfile.isOwner;
        }
        return super.onFragmentCreate();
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
            if (invoked) {
                simpleActionBar.closeSearchField();
            }
            return false;
        }
        if (!configChangesOnly && selectedCategory != null) {
            if (invoked) {
                selectedCategory = null;
                applyFilter(searchQuery);
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        List<EveAdminModels.AuditLogEntry> cachedEntries = repo.getCachedAuditLogs();
        if (cachedEntries != null && !cachedEntries.isEmpty()) {
            entries = cachedEntries;
            loading = false;
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                configChangesOnly ? "History" : "Audit Log",
                entries.isEmpty() ? "Loading..." : (configChangesOnly
                        ? (filteredEntries.size() + (filteredEntries.size() == 1 ? " edit" : " edits"))
                        : (entries.size() + " recent entries")),
                true,
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (!configChangesOnly && selectedCategory != null) {
                                selectedCategory = null;
                                applyFilter(searchQuery);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_CLEAR) {
                            confirmClearLogs();
                        } else if (id == MENU_ADMIN_FILTER) {
                            showAdminActorFilterPicker();
                        } else if (id == MENU_EXPORT) {
                            exportFilteredAuditLogs();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                    .setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                            applyFilter("");
                        }

                        @Override
                        public void onSearchCollapse() {
                            applyFilter("");
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString() : "";
                            applyFilter(next);
                        }
                    });
            searchItem.setSearchFieldHint("Search action, summary, or admin");
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.setContentDescription("More options");
            moreItem.addSubItem(MENU_ADMIN_FILTER, R.drawable.msg_groups, "Filter by Admin");
            moreItem.addSubItem(MENU_EXPORT, R.drawable.msg_share, "Export CSV");
            clearItem = moreItem.addSubItem(MENU_CLEAR, R.drawable.msg_delete, "Clear Logs");
            clearItem.setVisibility(isOwner ? View.VISIBLE : View.GONE);
        }

        if (!entries.isEmpty()) {
            applyFilter(searchQuery);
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
        loading = entries.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<List<EveAdminModels.AuditLogEntry>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.AuditLogEntry>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.AuditLogEntry> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        entries = data != null ? data : Collections.emptyList();
                        if (clearItem != null) {
                            clearItem.setVisibility(isOwner ? View.VISIBLE : View.GONE);
                        }
                        applyFilter(searchQuery);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load audit log.";
                        EveErrorReporter.reportAsyncFailure("EveAdminAuditLogFragment", "loadAuditLogs", errorText, httpStatus);
                        if (!entries.isEmpty()) {
                            BulletinFactory.of(EveAdminAuditLogFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateHeader();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            if (!isOwner) {
                try {
                    EveAdminModels.AdminProfile me = repo.fetchAdminMe(token);
                    if (me != null) {
                        isOwner = me.isOwner;
                    }
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminAuditLogFragment", "fetchAdminMe partial failure", t);
                }
            }
            repo.postSuccess(cb, repo.fetchAuditLogs(token, 100, targetUserId));
        });
    }

    private void applyFilter(String query) {
        searchQuery = query != null ? query.trim() : "";
        filteredEntries.clear();
        String q = searchQuery.toLowerCase(Locale.US);
        String activeCat = selectedCategory;
        String activeAdmin = selectedAdminEmail != null ? selectedAdminEmail.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AuditLogEntry e : entries) {
            if (!activeAdmin.isEmpty() && !activeAdmin.equalsIgnoreCase(e.adminEmail)) {
                continue;
            }
            if (activeCat != null && !CAT_ALL.equals(activeCat)) {
                if (CAT_CONFIG.equals(activeCat)) {
                    if (!isConfigChangeEntry(e.actionType)) {
                        continue;
                    }
                } else if (!activeCat.equals(classifyCategory(e.actionType))) {
                    continue;
                }
            }
            if (q.isEmpty()
                    || formatHumanTitle(e).toLowerCase(Locale.US).contains(q)
                    || e.actionType.toLowerCase(Locale.US).contains(q)
                    || e.description.toLowerCase(Locale.US).contains(q)
                    || e.adminEmail.toLowerCase(Locale.US).contains(q)) {
                filteredEntries.add(e);
            }
        }
        updateHeader();
        updateList();
    }

    private void updateHeader() {
        if (simpleActionBar == null) return;
        if (targetUserId != null && selectedCategory == null) {
            simpleActionBar.setTitle("Student Audit Log");
        } else if (selectedCategory != null) {
            simpleActionBar.setTitle(categoryTitle(selectedCategory));
        } else {
            simpleActionBar.setTitle("Audit Log");
        }
        String adminPart = !TextUtils.isEmpty(selectedAdminEmail) ? (" • " + formatActorName(selectedAdminEmail)) : "";
        String userPart = !TextUtils.isEmpty(targetUserLabel) ? (targetUserLabel + " • ") : "";
        if (!errorText.isEmpty() && entries.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else if (!searchQuery.isEmpty()) {
            simpleActionBar.setSubtitle(userPart + filteredEntries.size() + " matching" + adminPart);
        } else if (configChangesOnly || CAT_CONFIG.equals(selectedCategory)) {
            simpleActionBar.setSubtitle(userPart + filteredEntries.size() + (filteredEntries.size() == 1 ? " edit" : " edits") + adminPart);
        } else if (selectedCategory != null || !TextUtils.isEmpty(selectedAdminEmail) || targetUserId != null) {
            simpleActionBar.setSubtitle(userPart + filteredEntries.size() + " entries" + adminPart);
        } else {
            simpleActionBar.setSubtitle(entries.size() + " recent entries");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && entries.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Audit Log", errorText, this::reload);
            } else if (!loading && errorText.isEmpty() && !isShowingCategoriesHome() && filteredEntries.isEmpty()) {
                chrome.showEmptyState(
                        "No Audit Entries",
                        "No audit entries found in this view.",
                        StickerEmptyView.STICKER_TYPE_SEARCH,
                        null,
                        null);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private boolean isShowingCategoriesHome() {
        return selectedCategory == null && searchQuery.isEmpty() && TextUtils.isEmpty(selectedAdminEmail) && TextUtils.isEmpty(targetUserId);
    }

    private void showAdminActorFilterPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        java.util.LinkedHashSet<String> actors = new java.util.LinkedHashSet<>();
        for (EveAdminModels.AuditLogEntry e : entries) {
            if (!TextUtils.isEmpty(e.adminEmail)) {
                actors.add(e.adminEmail.trim());
            }
        }
        List<String> options = new ArrayList<>();
        List<String> values = new ArrayList<>();
        options.add("All Admins");
        values.add("");
        for (String actor : actors) {
            options.add(formatActorName(actor) + " (" + actor + ")");
            values.add(actor);
        }
        int[] icons = EveAdminDialogUi.uniformIcons(options.size(), R.drawable.settings_account);
        icons[0] = R.drawable.msg_list;
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter Recent Actions by Admin",
                options.toArray(new CharSequence[0]),
                icons,
                which -> {
                    if (which >= 0 && which < values.size()) {
                        String chosen = values.get(which);
                        selectedAdminEmail = TextUtils.isEmpty(chosen) ? null : chosen;
                        if (selectedAdminEmail != null && selectedCategory == null) {
                            selectedCategory = CAT_ALL;
                        }
                        applyFilter(searchQuery);
                    }
                });
    }

    private void exportFilteredAuditLogs() {
        List<EveAdminModels.AuditLogEntry> source = (selectedCategory == null && searchQuery.isEmpty() && TextUtils.isEmpty(selectedAdminEmail))
                ? entries
                : filteredEntries;
        if (source.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("No audit entries available to export.").show();
            return;
        }
        StringBuilder csv = new StringBuilder();
        csv.append("ID,Action Type,Summary,Admin Email,Timestamp\r\n");
        for (EveAdminModels.AuditLogEntry e : source) {
            csv.append(csvEscape(e.id)).append(',')
               .append(csvEscape(e.actionType)).append(',')
               .append(csvEscape(sanitizeDescription(e.description))).append(',')
               .append(csvEscape(e.adminEmail)).append(',')
               .append(csvEscape(EveAdminUiChrome.formatDateTime(e.timestamp))).append("\r\n");
        }
        EveAdminUiChrome.shareCsvFile(this, "eve_audit_log.csv", csv.toString(), "Export Audit Log CSV");
    }

    private static String csvEscape(String value) {
        String s = value != null ? value : "";
        if (!s.isEmpty() && ("=+-@\t\r".indexOf(s.charAt(0)) >= 0)) {
            s = "'" + s;
        }
        if (s.contains("\"") || s.contains(",") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Audit Log",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && entries.isEmpty()) {
            for (int i = 0; i < 5; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (isShowingCategoriesHome()) {
            int examsCount = countByCategory(CAT_EXAMS);
            int studentsCount = countByCategory(CAT_STUDENTS);
            int contentCount = countByCategory(CAT_CONTENT);
            int systemCount = countByCategory(CAT_SYSTEM);

            items.add(UItem.asHeader("Audit Categories"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_EXAMS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_folders,
                    "Exams & Tests",
                    "Exams, mock tests, questions & syllabus actions",
                    String.valueOf(examsCount)));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_STUDENTS,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.settings_account,
                    "Students & Premium",
                    "Account status, premium grants, orders & plans",
                    String.valueOf(studentsCount)));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_CONTENT,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.settings_sounds,
                    "Content & Polls",
                    "Polls, broadcasts, banners, reports & feedback",
                    String.valueOf(contentCount)));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_SYSTEM,
                    IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.settings_privacy,
                    "Admin & System",
                    "Admin roles, maintenance, crashes & config",
                    String.valueOf(systemCount)));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CAT_ALL,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_log,
                    "All Activity",
                    "Full chronological stream across all categories",
                    String.valueOf(entries.size())));
            items.add(UItem.asShadow(isOwner
                    ? "Tap a category to inspect activity, or tap delete above to clear logs."
                    : "Tap any category to filter activity."));
            return;
        }

        items.add(UItem.asHeader(selectedCategory != null ? categoryTitle(selectedCategory) : "Search Results"));
        if (filteredEntries.isEmpty()) {
            items.add(UItem.asShadow("No audit entries found in this view."));
            return;
        }

        for (int i = 0; i < filteredEntries.size(); i++) {
            EveAdminModels.AuditLogEntry entry = filteredEntries.get(i);
            String upper = entry.actionType.toUpperCase(Locale.US);
            int topColor;
            int bottomColor;
            int iconRes;
            if (upper.contains("DELETE") || upper.contains("REMOVE") || upper.contains("REVOKE") || upper.contains("DISABLE")) {
                topColor = IconBackgroundColors.RED.top;
                bottomColor = IconBackgroundColors.RED.bottom;
                iconRes = R.drawable.msg_delete;
            } else if (upper.contains("CREATE") || upper.contains("ADD") || upper.contains("GRANT") || upper.contains("PUBLISH") || upper.contains("RESOLVE")) {
                topColor = IconBackgroundColors.GREEN.top;
                bottomColor = IconBackgroundColors.GREEN.bottom;
                iconRes = R.drawable.msg_add;
            } else if (upper.contains("UPDATE") || upper.contains("EDIT") || upper.contains("CONFIG") || upper.contains("SAVE") || upper.contains("RIGHTS")) {
                topColor = IconBackgroundColors.BLUE.top;
                bottomColor = IconBackgroundColors.BLUE.bottom;
                iconRes = R.drawable.msg_edit;
            } else {
                topColor = IconBackgroundColors.ORANGE.top;
                bottomColor = IconBackgroundColors.ORANGE.bottom;
                iconRes = R.drawable.msg_log;
            }

            String summary = formatAuditRowSummary(entry.description);
            String actor = formatActorName(entry.adminEmail);
            String sub = !summary.isEmpty() ? (summary + " • " + actor) : actor;

            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_LOG_ID + i,
                    topColor, bottomColor,
                    iconRes,
                    formatHumanTitle(entry),
                    sub,
                    formatCompactDateTime(entry.timestamp)));
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_CAT_EXAMS) {
            selectedCategory = CAT_EXAMS;
            applyFilter(searchQuery);
            return;
        }
        if (item.id == ID_CAT_STUDENTS) {
            selectedCategory = CAT_STUDENTS;
            applyFilter(searchQuery);
            return;
        }
        if (item.id == ID_CAT_CONTENT) {
            selectedCategory = CAT_CONTENT;
            applyFilter(searchQuery);
            return;
        }
        if (item.id == ID_CAT_SYSTEM) {
            selectedCategory = CAT_SYSTEM;
            applyFilter(searchQuery);
            return;
        }
        if (item.id == ID_CAT_ALL) {
            selectedCategory = CAT_ALL;
            applyFilter(searchQuery);
            return;
        }
        int idx = item.id - BASE_LOG_ID;
        if (idx >= 0 && idx < filteredEntries.size()) {
            showEntryDetail(filteredEntries.get(idx));
        }
    }

    private void confirmClearLogs() {
        if (!isOwner) return;
        Activity activity = getParentActivity();
        if (activity == null) return;

        final boolean scopedCategory = selectedCategory != null && !CAT_ALL.equals(selectedCategory);
        String title = scopedCategory
                ? "Clear " + categoryTitle(selectedCategory) + " Logs"
                : "Clear All Audit Logs";
        String msg = scopedCategory
                ? "Permanently delete all audit log entries in " + categoryTitle(selectedCategory) + "? This cannot be undone."
                : "Permanently delete all audit log entries across EVE Admin Control Center? This cannot be undone.";

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("Clear Logs", (d, w) -> executeClearLogs(scopedCategory ? selectedCategory : null))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }

    private void executeClearLogs(@Nullable String category) {
        EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
            @Override
            public void onSuccess(Integer deletedCount) {
                if (destroyed) return;
                int count = deletedCount != null ? deletedCount : 0;
                BulletinFactory.of(EveAdminAuditLogFragment.this)
                        .createSimpleBulletin(R.raw.ic_delete, "Cleared " + count + " audit log entry(s).").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminAuditLogFragment.this)
                        .createErrorBulletin(message != null ? message : "Unable to clear audit logs.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.deleteAuditLogs(token, category)));
    }

    private void showEntryDetail(EveAdminModels.AuditLogEntry entry) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        String actorFull = !TextUtils.isEmpty(entry.adminEmail) ? entry.adminEmail : "System";
        String diffBody = formatDiffLines(entry.description);
        String copyText = formatHumanTitle(entry)
                + "\nBy: " + actorFull
                + "\nTime: " + EveAdminUiChrome.formatDateTime(entry.timestamp)
                + (!diffBody.isEmpty() ? "\n\nChanges:\n" + diffBody : "");

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(14), dp(20), dp(14));

        TextView titleTv = new TextView(activity);
        titleTv.setText(formatHumanTitle(entry));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView metaTv = new TextView(activity);
        metaTv.setText(actorFull + " • " + EveAdminUiChrome.formatDateTime(entry.timestamp));
        metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        metaTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        metaTv.setPadding(0, dp(3), 0, dp(12));
        root.addView(metaTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(activity);
        LinearLayout diffCard = new LinearLayout(activity);
        diffCard.setOrientation(LinearLayout.VERTICAL);
        diffCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        diffCard.setBackground(Theme.createRoundRectDrawable(
                dp(12), Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray3, rp), 0.10f)));

        TextView diffTv = new TextView(activity);
        diffTv.setText(!diffBody.isEmpty() ? diffBody : "No field-level diff details recorded.");
        diffTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        diffTv.setLineSpacing(dp(3), 1f);
        diffTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        diffTv.setTextIsSelectable(true);
        diffCard.addView(diffTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        scroll.addView(diffCard, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        LinearLayout buttons = new LinearLayout(activity);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        BottomSheet[] holder = new BottomSheet[1];

        TextView closeBtn = EveAdminDialogUi.makeSheetButton(activity, LocaleController.getString(R.string.Close), false, rp);
        closeBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        buttons.addView(closeBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 6, 0));

        TextView copyBtn = EveAdminDialogUi.makeSheetButton(activity, "Copy Diff", true, rp);
        copyBtn.setOnClickListener(v -> {
            if (AndroidUtilities.addToClipboard(copyText)) {
                BulletinFactory.of(EveAdminAuditLogFragment.this).createCopyBulletin("Diff copied").show();
            }
            if (holder[0] != null) holder[0].dismiss();
        });
        buttons.addView(copyBtn, LayoutHelper.createLinear(0, 44, 1f, 6, 0, 0, 0));
        root.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        BottomSheet.Builder builder = new BottomSheet.Builder(activity, false, rp);
        builder.setCustomView(root);
        BottomSheet sheet = builder.create();
        holder[0] = sheet;
        showDialog(sheet);
    }

    static String formatCompactDateTime(long epochMs) {
        if (epochMs <= 0L) {
            return "-";
        }
        return new java.text.SimpleDateFormat("dd MMM, HH:mm", Locale.US).format(new java.util.Date(epochMs));
    }

    static String formatDiffLines(String raw) {
        String cleaned = sanitizeDescription(raw);
        if (cleaned.isEmpty()) {
            return "";
        }
        String normalized = cleaned.replace("\r\n", "\n").replace("\r", "\n");
        if (!normalized.contains("\n") && (normalized.contains("; ") || normalized.contains(" • "))) {
            normalized = normalized.replace("; ", "\n").replace(" • ", "\n");
        }
        String[] lines = normalized.split("\n+");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String part = line.trim();
            while (part.startsWith("•") || part.startsWith("-")) {
                part = part.substring(1).trim();
            }
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append("• ").append(part);
        }
        return sb.toString();
    }

    private int countByCategory(String cat) {
        int count = 0;
        for (EveAdminModels.AuditLogEntry e : entries) {
            if (cat.equals(classifyCategory(e.actionType))) {
                count++;
            }
        }
        return count;
    }

    public static String classifyCategory(String actionType) {
        String upper = actionType != null ? actionType.trim().toUpperCase(Locale.US) : "";
        if (upper.startsWith("EXAM_") || upper.startsWith("TEST_") || upper.startsWith("GENERATED_TEST_")
                || upper.startsWith("QUESTION_") || upper.startsWith("SYLLABUS_") || "JOB_RETRIED".equals(upper)) {
            return CAT_EXAMS;
        }
        if (upper.startsWith("USER_") || upper.startsWith("PREMIUM_") || upper.startsWith("PAYMENT_")) {
            return CAT_STUDENTS;
        }
        if (upper.startsWith("POLL_") || upper.startsWith("BROADCAST_") || upper.startsWith("BANNER_")
                || upper.startsWith("REPORT_") || upper.startsWith("FEEDBACK_")
                || upper.startsWith("APP_CONTENT_") || "FLOATING_LINK_UPDATED".equals(upper)) {
            return CAT_CONTENT;
        }
        return CAT_SYSTEM;
    }

    private static boolean isConfigChangeEntry(String actionType) {
        String upper = actionType != null ? actionType.trim().toUpperCase(Locale.US) : "";
        return "CONFIG_UPDATED".equals(upper)
                || "MAINTENANCE_TOGGLED".equals(upper)
                || upper.startsWith("APP_CONTENT_")
                || "FLOATING_LINK_UPDATED".equals(upper)
                || upper.startsWith("ANNOUNCEMENT_CHANNEL_");
    }

    private static String categoryTitle(String cat) {
        if (CAT_EXAMS.equals(cat)) return "Exams & Tests";
        if (CAT_STUDENTS.equals(cat)) return "Students & Premium";
        if (CAT_CONTENT.equals(cat)) return "Content & Polls";
        if (CAT_SYSTEM.equals(cat)) return "Admin & System";
        if (CAT_CONFIG.equals(cat)) return "History";
        return "All Activity";
    }

    private static String formatHumanTitle(EveAdminModels.AuditLogEntry entry) {
        String upper = entry.actionType != null ? entry.actionType.trim().toUpperCase(Locale.US) : "";
        switch (upper) {
            case "EXAM_CREATED": return "Created Exam";
            case "EXAM_UPDATED": return "Updated Exam Settings";
            case "EXAM_DELETED": return "Deleted Exam";
            case "EXAM_EXPORTED": return "Exported Exam Data";
            case "GENERATED_TEST_CREATED": return "Generated Mock Test";
            case "GENERATED_TEST_STATUS_UPDATED": return "Updated Mock Test Status";
            case "GENERATED_TEST_DELETED": return "Deleted Mock Test";
            case "QUESTION_CREATED": return "Added Question";
            case "QUESTION_UPDATED": return "Updated Question";
            case "QUESTION_DELETED": return "Deleted Question";
            case "SYLLABUS_UPLOADED": return "Uploaded Syllabus PDF";
            case "SYLLABUS_REMOVED": return "Removed Syllabus PDF";
            case "SYLLABUS_REASSIGNED": return "Reassigned Syllabus PDF";
            case "USER_STATUS_TOGGLED": return "Updated Student Account Status";
            case "PREMIUM_GRANTED": return "Granted EVE Premium";
            case "PREMIUM_EXTENDED": return "Extended EVE Premium";
            case "PREMIUM_REVOKED": return "Revoked EVE Premium";
            case "PREMIUM_CONFIG_UPDATED": return "Updated Premium & UPI Settings";
            case "ADMIN_ADDED": return "Added Administrator";
            case "ADMIN_RIGHTS_CHANGED": return "Updated Admin Permissions";
            case "ADMIN_REMOVED": return "Removed Administrator";
            case "MAINTENANCE_TOGGLED": return "Toggled Maintenance Mode";
            case "CONFIG_UPDATED": return "Updated App Configuration";
            case "CRASH_RESOLVED": return "Marked Crash Fixed";
            case "CRASH_DELETED": return "Deleted Crash Signature";
            case "REPORT_DISMISSED": return "Dismissed Question Report";
            case "REPORT_BATCH_DISMISSED": return "Batch Dismissed Reports";
            case "REPORT_DELETED": return "Deleted Question Report";
            case "JOB_RETRIED": return "Retried AI Generation Job";
            default: return EveAdminUiChrome.formatActionTitle(entry.actionType);
        }
    }

    static String formatAuditRowSummary(String raw) {
        String cleaned = sanitizeDescription(raw);
        if (cleaned.isEmpty()) {
            return "";
        }
        String[] lines = cleaned.split("\\r?\\n+");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String part = line.trim();
            while (part.startsWith("•") || part.startsWith("-")) {
                part = part.substring(1).trim();
            }
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(part);
            if (sb.length() >= 84) break;
        }
        String singleLine = sb.toString().replaceAll("\\s{2,}", " ").trim();
        return singleLine.length() <= 84 ? singleLine : (singleLine.substring(0, 81) + "...");
    }

    private static String sanitizeDescription(String raw) {
        if (raw == null) return "";
        String cleaned = UUID_PATTERN.matcher(raw).replaceAll("").trim();
        cleaned = cleaned.replaceAll("[ \\t]{2,}", " ").replaceAll("\\(\\s*\\)", "").trim();
        return cleaned;
    }

    private static String formatActorName(String email) {
        if (TextUtils.isEmpty(email)) return "System";
        int at = email.indexOf('@');
        return at > 0 ? email.substring(0, at) : email;
    }
}
