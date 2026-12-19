package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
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
import java.util.regex.Pattern;

/**
 * Append-only Telegram "Recent Actions" chronological audit feed with
 * server-side filters (category, range, admin, search) and composite cursor pagination.
 */
public class EveAdminAuditLogFragment extends BaseFragment {

    public static final String CAT_EXAMS = "exams";
    public static final String CAT_TESTS = "tests";
    public static final String CAT_REPORTS = "reports";
    public static final String CAT_STUDENTS = "students";
    public static final String CAT_PREMIUM = "premium";
    public static final String CAT_CONTENT = "content";
    public static final String CAT_SYSTEM = "system";
    public static final String CAT_CONFIG = "config";
    public static final String CAT_ALL = "all";

    private static final int PAGE_SIZE = 50;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER_CAT = 2;
    private static final int MENU_ADMIN_FILTER = 3;
    private static final int MENU_RANGE_FILTER = 4;
    private static final int MENU_EXPORT = 5;
    private static final int MENU_MORE = 6;

    private static final int ID_RETRY = 101;
    private static final int ID_LOAD_MORE = 102;
    private static final int BASE_LOG_ID = 1000;

    private static final String[] CATEGORY_KEYS = new String[]{CAT_ALL, CAT_EXAMS, CAT_TESTS, CAT_REPORTS, CAT_STUDENTS, CAT_PREMIUM, CAT_CONFIG, CAT_SYSTEM};
    private static final String[] CATEGORY_LABELS = new String[]{"All", "Exams", "Tests", "Reports", "Students", "Premium", "Config", "System"};
    private static final long IST_OFFSET_MS = 19_800_000L;

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "'?[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}'?");

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Handler searchHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingSearchRunnable;
    private final boolean configChangesOnly;
    @Nullable private final String targetUserId;
    @Nullable private final String targetUserLabel;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private boolean loading = true;
    private boolean loadingMore = false;
    private boolean hasMore = false;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private String selectedCategory;
    private String selectedRange = "all";
    @Nullable private String selectedAdminEmail = null;
    @Nullable private String nextCursor = null;
    private List<EveAdminModels.AuditLogEntry> entries = new ArrayList<>();

    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(() -> reload(true));
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> reload(true));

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
        this.selectedCategory = configChangesOnly ? CAT_CONFIG : CAT_ALL;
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

        if (targetUserId == null && !configChangesOnly) {
            List<EveAdminModels.AuditLogEntry> cachedEntries = repo.getCachedAuditLogs();
            if (cachedEntries != null && !cachedEntries.isEmpty()) {
                entries = new ArrayList<>(cachedEntries);
                loading = false;
            }
        }

        String title = configChangesOnly
                ? "Config History"
                : (targetUserLabel != null ? ("Actions: " + targetUserLabel) : "Recent Actions");

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                title,
                buildSubtitle(),
                true,
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_FILTER_CAT) {
                            showCategoryPicker();
                        } else if (id == MENU_ADMIN_FILTER) {
                            showAdminActorFilterPicker();
                        } else if (id == MENU_RANGE_FILTER) {
                            showRangePicker();
                        } else if (id == MENU_EXPORT) {
                            exportAuditLogsCsv();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        if (listView != null) {
            listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                    if (dy <= 0 || loading || loadingMore || !hasMore) return;
                    RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
                    if (lm instanceof LinearLayoutManager) {
                        int lastVisible = ((LinearLayoutManager) lm).findLastVisibleItemPosition();
                        int total = lm.getItemCount();
                        if (total > 0 && lastVisible >= total - 5) {
                            reload(false);
                        }
                    }
                }
            });
        }

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                    .setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                        }

                        @Override
                        public void onSearchCollapse() {
                            if (!searchQuery.isEmpty()) {
                                searchQuery = "";
                                scheduleReload();
                            }
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString().trim() : "";
                            if (!next.equals(searchQuery)) {
                                searchQuery = next;
                                scheduleReload();
                            }
                        }
                    });
            searchItem.setSearchFieldHint("Search action, summary, target, or admin");
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.setContentDescription("More options");
            moreItem.addSubItem(MENU_FILTER_CAT, R.drawable.msg_folders, "Filter by Category");
            moreItem.addSubItem(MENU_RANGE_FILTER, R.drawable.msg_calendar2, "Time Range");
            moreItem.addSubItem(MENU_ADMIN_FILTER, R.drawable.msg_groups, "Filter by Admin");
            moreItem.addSubItem(MENU_EXPORT, R.drawable.msg_share, "Export Filtered CSV");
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
        cancelPendingSearch();
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void cancelPendingSearch() {
        if (pendingSearchRunnable != null) {
            searchHandler.removeCallbacks(pendingSearchRunnable);
            pendingSearchRunnable = null;
        }
    }

    private void scheduleReload() {
        cancelPendingSearch();
        pendingSearchRunnable = () -> {
            pendingSearchRunnable = null;
            if (!destroyed) reload(true);
        };
        searchHandler.postDelayed(pendingSearchRunnable, 320L);
    }

    private void reload(boolean reset) {
        if (destroyed) return;
        if (reset) {
            loading = entries.isEmpty();
            loadingMore = false;
            nextCursor = null;
            hasMore = false;
            errorText = "";
        } else {
            if (loadingMore || !hasMore || TextUtils.isEmpty(nextCursor)) return;
            loadingMore = true;
        }
        updateList();

        final String reqCursor = reset ? null : nextCursor;
        final String reqCategory = selectedCategory;
        final String reqRange = selectedRange;
        final String reqAdmin = selectedAdminEmail;
        final String reqQuery = searchQuery;

        EveAdminRepository.ResultCallback<EveAdminModels.AuditLogPage> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AuditLogPage>() {
                    @Override
                    public void onSuccess(EveAdminModels.AuditLogPage page) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        errorText = "";
                        autoSync.markSynced();
                        List<EveAdminModels.AuditLogEntry> incoming = page != null ? page.entries : Collections.emptyList();
                        if (reset) {
                            entries = new ArrayList<>(incoming);
                        } else {
                            Set<String> seenIds = new LinkedHashSet<>();
                            for (EveAdminModels.AuditLogEntry e : entries) {
                                if (e != null && !TextUtils.isEmpty(e.id)) seenIds.add(e.id);
                            }
                            for (EveAdminModels.AuditLogEntry e : incoming) {
                                if (e != null && (TextUtils.isEmpty(e.id) || seenIds.add(e.id))) {
                                    entries.add(e);
                                }
                            }
                        }
                        nextCursor = page != null ? page.nextCursor : null;
                        hasMore = page != null && page.hasMore && !TextUtils.isEmpty(nextCursor);
                        updateSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load recent actions.";
                        EveErrorReporter.reportAsyncFailure("EveAdminAuditLogFragment", "reload", errorText, httpStatus);
                        if (!entries.isEmpty()) {
                            BulletinFactory.of(EveAdminAuditLogFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };

        repo.runWithAdminToken(cb, token -> repo.postSuccess(
                cb,
                repo.fetchAuditLogsPage(token, PAGE_SIZE, reqCursor, reqCategory, reqAdmin, null, reqRange, reqQuery, targetUserId)));
    }

    private String buildSubtitle() {
        List<String> parts = new ArrayList<>();
        if (loading && entries.isEmpty()) {
            return "Loading...";
        }
        parts.add(entries.size() + (hasMore ? "+" : "") + " actions");
        if (!CAT_ALL.equals(selectedCategory)) parts.add(categoryTitle(selectedCategory));
        if (!"all".equals(selectedRange)) parts.add("today".equals(selectedRange) ? "Today" : "7d");
        if (!TextUtils.isEmpty(selectedAdminEmail)) parts.add(formatActorName(selectedAdminEmail));
        parts.add("Append-only");
        return TextUtils.join(" • ", parts);
    }

    private void updateSubtitle() {
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(buildSubtitle());
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && entries.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Recent Actions", errorText, () -> reload(true));
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty() && !entries.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Recent Actions",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && entries.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader(targetUserLabel != null ? ("Timeline for " + targetUserLabel) : "Recent Actions (Append-Only)"));

        if (entries.isEmpty()) {
            items.add(UItem.asShadow("No audit actions match the current filters."));
            return;
        }

        String lastDateHeader = null;
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < entries.size(); i++) {
            EveAdminModels.AuditLogEntry e = entries.get(i);
            String dateHeader = formatIstDateHeader(e.timestamp, nowMs);
            if (!dateHeader.equals(lastDateHeader)) {
                items.add(UItem.asHeader(dateHeader));
                lastDateHeader = dateHeader;
            }
            String cat = classifyCategory(e.actionType);
            IconBackgroundColors bg = iconBgForCategory(cat, e.actionType);
            int iconRes = iconResForCategory(cat, e.actionType);
            String summary = formatAuditRowSummary(e.description);
            String actor = formatActorName(e.adminEmail);
            String sub = summary.isEmpty() ? actor : (actor + " • " + summary);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_LOG_ID + i,
                    bg.top, bg.bottom,
                    iconRes,
                    formatHumanTitle(e),
                    sub,
                    formatCompactDateTime(e.timestamp)));
        }

        if (hasMore) {
            items.add(UItem.asButton(ID_LOAD_MORE, R.drawable.msg_download, loadingMore ? "Loading older actions..." : "Load More Actions").accent());
        }
        items.add(UItem.asShadow("Audit entries are immutable and protected by database append-only triggers."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload(true);
            return;
        }
        if (item.id == ID_LOAD_MORE) {
            reload(false);
            return;
        }
        int idx = item.id - BASE_LOG_ID;
        if (idx >= 0 && idx < entries.size()) {
            showEntryDetail(entries.get(idx));
        }
    }

    private void showRangePicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String[] labels = new String[]{"All Time", "Today (IST)", "Last 7 Days"};
        String[] values = new String[]{"all", "today", "7d"};
        int checked = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(selectedRange)) checked = i;
        }
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Time Range")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    if (which >= 0 && which < values.length && !values[which].equals(selectedRange)) {
                        selectedRange = values[which];
                        updateSubtitle();
                        reload(true);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void showAdminActorFilterPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        LinkedHashSet<String> actors = new LinkedHashSet<>();
        for (EveAdminModels.AuditLogEntry e : entries) {
            if (!TextUtils.isEmpty(e.adminEmail)) {
                actors.add(e.adminEmail.trim().toLowerCase(Locale.US));
            }
        }
        if (!TextUtils.isEmpty(selectedAdminEmail)) {
            actors.add(selectedAdminEmail.trim().toLowerCase(Locale.US));
        }
        List<String> list = new ArrayList<>(actors);
        Collections.sort(list);
        CharSequence[] labels = new CharSequence[list.size() + 1];
        labels[0] = "All Admins";
        int checked = 0;
        for (int i = 0; i < list.size(); i++) {
            labels[i + 1] = list.get(i);
            if (list.get(i).equalsIgnoreCase(selectedAdminEmail)) checked = i + 1;
        }
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Filter by Admin")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    String next = which <= 0 ? null : list.get(which - 1);
                    if (!TextUtils.equals(next, selectedAdminEmail)) {
                        selectedAdminEmail = next;
                        updateSubtitle();
                        reload(true);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void showCategoryPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        int checked = 0;
        for (int i = 0; i < CATEGORY_KEYS.length; i++) {
            if (CATEGORY_KEYS[i].equals(selectedCategory)) checked = i;
        }
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Filter by Category")
                .setSingleChoiceItems(CATEGORY_LABELS, checked, (d, which) -> {
                    d.dismiss();
                    if (which >= 0 && which < CATEGORY_KEYS.length && !CATEGORY_KEYS[which].equals(selectedCategory)) {
                        selectedCategory = CATEGORY_KEYS[which];
                        updateSubtitle();
                        reload(true);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void exportAuditLogsCsv() {
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Preparing filtered audit CSV (up to 5,000 rows)...").show();
        final String reqCategory = selectedCategory;
        final String reqRange = selectedRange;
        final String reqAdmin = selectedAdminEmail;
        final String reqQuery = searchQuery;
        EveAdminRepository.ResultCallback<EveAdminModels.CsvExportBundle> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.CsvExportBundle>() {
                    @Override
                    public void onSuccess(EveAdminModels.CsvExportBundle bundle) {
                        if (destroyed || bundle == null) return;
                        EveAdminUiChrome.shareCsvFile(
                                EveAdminAuditLogFragment.this,
                                bundle.filename,
                                bundle.csv,
                                "Share Recent Actions CSV (" + bundle.rowCount + " rows)");
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminAuditLogFragment.this)
                                .createErrorBulletin(message != null ? message : "Unable to export audit CSV.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(
                cb,
                repo.exportAuditLogsCsv(token, reqCategory, reqAdmin, null, reqRange, reqQuery, targetUserId)));
    }

    private void showEntryDetail(EveAdminModels.AuditLogEntry entry) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        String actorLabel = formatActorName(entry.adminEmail);
        String actorFull = !TextUtils.isEmpty(entry.adminEmail)
                ? (actorLabel.equals("EVE MCP (AI)") ? ("EVE MCP (AI) • " + entry.adminEmail) : entry.adminEmail)
                : "System";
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

    private static IconBackgroundColors iconBgForCategory(String cat, String actionType) {
        String upper = actionType != null ? actionType.toUpperCase(Locale.US) : "";
        if (upper.contains("DELETED") || upper.contains("REVOKED") || upper.contains("REMOVED") || upper.contains("REFUND")) {
            return IconBackgroundColors.RED;
        }
        if (CAT_EXAMS.equals(cat)) return IconBackgroundColors.BLUE;
        if (CAT_STUDENTS.equals(cat)) return IconBackgroundColors.PURPLE;
        if (CAT_CONTENT.equals(cat)) return IconBackgroundColors.ORANGE;
        return IconBackgroundColors.CYAN;
    }

    private static int iconResForCategory(String cat, String actionType) {
        String upper = actionType != null ? actionType.toUpperCase(Locale.US) : "";
        if (upper.contains("DELETED") || upper.contains("REMOVED")) return R.drawable.msg_delete;
        if (CAT_EXAMS.equals(cat)) return R.drawable.msg_list;
        if (CAT_STUDENTS.equals(cat)) return R.drawable.msg_groups;
        if (CAT_CONTENT.equals(cat)) return R.drawable.msg_edit;
        return R.drawable.msg_log;
    }

    private static String formatIstDateHeader(long epochMs, long nowMs) {
        if (epochMs <= 0L) return "Unknown Date";
        long dayMs = 86_400_000L;
        long entryDay = (epochMs + IST_OFFSET_MS) / dayMs;
        long todayDay = (nowMs + IST_OFFSET_MS) / dayMs;
        if (entryDay == todayDay) return "Today";
        if (entryDay == todayDay - 1) return "Yesterday";
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("dd MMM yyyy", Locale.US);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Kolkata"));
        return fmt.format(new java.util.Date(epochMs));
    }

    static String formatCompactDateTime(long epochMs) {
        if (epochMs <= 0L) return "-";
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("HH:mm", Locale.US);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Kolkata"));
        return fmt.format(new java.util.Date(epochMs));
    }

    static String formatDiffLines(String raw) {
        String cleaned = sanitizeDescription(raw);
        if (cleaned.isEmpty()) return "";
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

    private static String categoryTitle(String cat) {
        if (CAT_EXAMS.equals(cat)) return "Exams";
        if (CAT_TESTS.equals(cat)) return "Tests";
        if (CAT_REPORTS.equals(cat)) return "Reports";
        if (CAT_STUDENTS.equals(cat)) return "Students";
        if (CAT_PREMIUM.equals(cat)) return "Premium";
        if (CAT_CONTENT.equals(cat)) return "Content";
        if (CAT_CONFIG.equals(cat)) return "Config";
        if (CAT_SYSTEM.equals(cat)) return "System";
        return "All";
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
            case "PREMIUM_CONFIG_UPDATED": return "Updated Premium Settings";
            case "ORDER_REFUNDED": return "Refunded Order";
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
            default: return EveAdminUiChrome.formatActionTitle(entry.actionType);
        }
    }

    static String formatAuditRowSummary(String raw) {
        String cleaned = sanitizeDescription(raw);
        if (cleaned.isEmpty()) return "";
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
        return cleaned.replaceAll("[ \\t]{2,}", " ").replaceAll("\\(\\s*\\)", "").trim();
    }

    private static String formatActorName(String email) {
        if (TextUtils.isEmpty(email)) return "System";
        String lower = email.trim().toLowerCase(Locale.US);
        if (lower.contains("mcp") || lower.contains("eve-mcp")) {
            return "EVE MCP (AI)";
        }
        int at = email.indexOf('@');
        return at > 0 ? email.substring(0, at) : email;
    }
}
