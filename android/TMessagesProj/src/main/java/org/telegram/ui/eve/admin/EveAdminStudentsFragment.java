package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Full-screen Telegram-native Student Directory with Overview Stats card,
 * quick filters (All, Online, Premium, Suspended), exam category filter, sorting, and bulk actions.
 */
public class EveAdminStudentsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_CATEGORY = 2;
    private static final int MENU_SORT = 3;
    private static final int ACTION_BULK_ENABLE = 10;
    private static final int ACTION_BULK_SUSPEND = 11;

    private static final int ID_RETRY = 101;
    private static final int ID_LOAD_MORE = 102;
    private static final int ID_SUMMARY_ROW = 103;
    private static final int BASE_STUDENT_ID = 1000;
    private static final int PAGE_SIZE = 50;
    private static final long SEARCH_DEBOUNCE_MS = 300L;

    public static final String FILTER_ALL = "all";
    public static final String FILTER_ONLINE = "online";
    public static final String FILTER_PREMIUM = "premium";
    public static final String FILTER_SUSPENDED = "banned";

    private static final String SORT_LAST_ACTIVE = "last_active";
    private static final String SORT_NEWEST_JOINED = "newest";
    private static final String SORT_NAME = "name";

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;

    private final List<EveAdminModels.AdminStudentItem> students = new ArrayList<>();
    private final HashSet<String> selectedIds = new HashSet<>();
    private final LinkedHashSet<String> knownCategories = new LinkedHashSet<>();
    private String currentQuery = "";
    private String currentFilter = FILTER_ALL;
    private String currentCategory = "all";
    private String currentSort = SORT_LAST_ACTIVE;
    private int summaryTotal = 0;
    private int summaryPremium = 0;
    private int summaryOnline = 0;
    private int summarySuspended = 0;
    private int currentPage = 1;
    private boolean loading = true;
    private boolean loadingMore = false;
    private boolean destroyed = false;
    private String errorText = "";
    private int searchSeq = 0;

    private final Runnable pendingSearchRunnable = () -> loadPage(1, false);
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

        knownCategories.add("General");
        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null) {
            summaryTotal = cached.totalStudents;
            summaryPremium = cached.activePremiumUsers;
            summaryOnline = cached.activeStudents;
        }
        EveAdminRepository.StudentsPageResult cachedStudents = repo.getCachedStudentsDefault();
        if (cachedStudents != null && !cachedStudents.users.isEmpty()) {
            students.clear();
            students.addAll(cachedStudents.users);
            collectCategories(students);
            summaryTotal = cachedStudents.totalCount;
            summaryPremium = cachedStudents.premiumCount;
            summaryOnline = cachedStudents.onlineCount;
            summarySuspended = cachedStudents.bannedCount;
        }
        loading = students.isEmpty();

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Students",
                students.isEmpty() ? "Loading directory..." : summaryTotal + " registered",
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
                        } else if (id == MENU_CATEGORY) {
                            showCategoryFilterPicker();
                        } else if (id == MENU_SORT) {
                            showSortPicker();
                        } else if (id == ACTION_BULK_ENABLE) {
                            confirmBulkStatus(false);
                        } else if (id == ACTION_BULK_SUSPEND) {
                            confirmBulkStatus(true);
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            actionMode.addItem(ACTION_BULK_ENABLE, R.drawable.ic_ab_done, getResourceProvider());
            actionMode.addItem(ACTION_BULK_SUSPEND, R.drawable.msg_block, getResourceProvider());
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                    .setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                            scheduleSearch("");
                        }

                        @Override
                        public void onSearchCollapse() {
                            scheduleSearch("");
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString() : "";
                            scheduleSearch(next);
                        }
                    });
            searchItem.setSearchFieldHint("Search name, @username, email");
            menu.addItem(MENU_CATEGORY, R.drawable.menu_tag_filter, getResourceProvider());
            menu.addItem(MENU_SORT, R.drawable.menu_sort_date, getResourceProvider());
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
        searchSeq++;
        AndroidUtilities.cancelRunOnUIThread(pendingSearchRunnable);
        super.onFragmentDestroy();
    }

    public void reload() {
        loadPage(1, false);
    }

    private void collectCategories(List<EveAdminModels.AdminStudentItem> list) {
        if (list == null) return;
        for (EveAdminModels.AdminStudentItem item : list) {
            if (item != null && !TextUtils.isEmpty(item.category)) {
                knownCategories.add(item.category.trim());
            }
        }
    }

    private void scheduleSearch(String query) {
        String normalized = query != null ? query.trim() : "";
        if (TextUtils.equals(normalized, currentQuery) && !loading) {
            return;
        }
        currentQuery = normalized;
        AndroidUtilities.cancelRunOnUIThread(pendingSearchRunnable);
        AndroidUtilities.runOnUIThread(pendingSearchRunnable, SEARCH_DEBOUNCE_MS);
    }

    private void loadPage(int page, boolean append) {
        if (destroyed) {
            return;
        }
        final int seq = ++searchSeq;
        final String querySnapshot = currentQuery;
        final String filterSnapshot = currentFilter;
        final String categorySnapshot = currentCategory;
        final String sortSnapshot = currentSort;
        if (append) {
            loadingMore = true;
            updateList();
        } else {
            loading = students.isEmpty();
            errorText = "";
            if (loading) {
                updateList();
            }
        }

        EveAdminRepository.ResultCallback<EveAdminRepository.StudentsPageResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminRepository.StudentsPageResult>() {
                    @Override
                    public void onSuccess(EveAdminRepository.StudentsPageResult data) {
                        if (destroyed || seq != searchSeq) {
                            return;
                        }
                        loading = false;
                        loadingMore = false;
                        errorText = "";
                        autoSync.markSynced();
                        currentPage = page;
                        if (!append) {
                            students.clear();
                        }
                        if (data != null) {
                            students.addAll(data.users);
                            collectCategories(data.users);
                            summaryTotal = data.totalCount;
                            summaryPremium = data.premiumCount;
                            summaryOnline = data.onlineCount;
                            summarySuspended = data.bannedCount;
                        }
                        updateHeaderSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed || seq != searchSeq) {
                            return;
                        }
                        loading = false;
                        loadingMore = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load students.";
                        EveErrorReporter.reportAsyncFailure("EveAdminStudentsFragment", "searchStudents", errorText, httpStatus);
                        if (!students.isEmpty()) {
                            BulletinFactory.of(EveAdminStudentsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateHeaderSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.searchStudentsWithSummary(token, querySnapshot, filterSnapshot, categorySnapshot, sortSnapshot, page, PAGE_SIZE)));
    }

    private void updateHeaderSubtitle() {
        if (simpleActionBar == null) {
            return;
        }
        String sortSuffix = SORT_NEWEST_JOINED.equals(currentSort) ? " • Newest"
                : (SORT_NAME.equals(currentSort) ? " • Name" : "");
        String catSuffix = !"all".equalsIgnoreCase(currentCategory) ? (" • " + currentCategory) : "";
        if (!errorText.isEmpty() && students.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else if (!currentQuery.isEmpty() || !FILTER_ALL.equals(currentFilter) || !"all".equalsIgnoreCase(currentCategory)) {
            simpleActionBar.setSubtitle(students.size() + " matching" + catSuffix + sortSuffix);
        } else {
            simpleActionBar.setSubtitle(summaryTotal + " registered" + sortSuffix);
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && students.isEmpty() && !errorText.isEmpty() && currentQuery.isEmpty() && FILTER_ALL.equals(currentFilter)) {
                chrome.showErrorState("Couldn't Load Students", errorText, this::reload);
            } else if (!loading && students.isEmpty()) {
                chrome.showEmptyState(
                        "No Students Found",
                        FILTER_ALL.equals(currentFilter) && "all".equalsIgnoreCase(currentCategory) && currentQuery.isEmpty()
                                ? "Registered students will appear here once they sign in."
                                : "No students match your current filter or search.",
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

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SUMMARY_ROW,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_groups,
                summaryTotal + " Registered Students",
                summaryOnline + " online • " + summaryPremium + " premium • " + summarySuspended + " suspended",
                null));

        final String[] filterKeys = new String[]{FILTER_ALL, FILTER_ONLINE, FILTER_PREMIUM, FILTER_SUSPENDED};
        int filterIdx = 0;
        for (int i = 0; i < filterKeys.length; i++) {
            if (Objects.equals(filterKeys[i], currentFilter)) {
                filterIdx = i;
                break;
            }
        }
        items.add(UItem.asSlideView(
                new String[]{
                        "All (" + Math.max(0, summaryTotal) + ")",
                        "Online (" + Math.max(0, summaryOnline) + ")",
                        "Premium (" + Math.max(0, summaryPremium) + ")",
                        "Suspended (" + Math.max(0, summarySuspended) + ")"
                },
                filterIdx,
                idx -> {
                    if (idx != null && idx >= 0 && idx < filterKeys.length && !Objects.equals(currentFilter, filterKeys[idx])) {
                        currentFilter = filterKeys[idx];
                        loadPage(1, false);
                    }
                }));
        items.add(UItem.asShadow(null));

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Students",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && students.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (students.isEmpty()) {
            return;
        }

        String listTitle;
        if (FILTER_ONLINE.equals(currentFilter)) listTitle = "Online Students";
        else if (FILTER_PREMIUM.equals(currentFilter)) listTitle = "Premium Subscribers";
        else if (FILTER_SUSPENDED.equals(currentFilter)) listTitle = "Suspended Students";
        else listTitle = currentQuery.isEmpty() ? "Registered Students" : "Search Results";
        if (!"all".equalsIgnoreCase(currentCategory)) {
            listTitle += " • " + currentCategory;
        }

        items.add(UItem.asHeader(listTitle));
        for (int i = 0; i < students.size(); i++) {
            EveAdminModels.AdminStudentItem st = students.get(i);
            boolean isSel = selectedIds.contains(st.id);
            String identity = !st.username.isEmpty()
                    ? ("@" + st.username)
                    : (!st.email.isEmpty() ? st.email : "Student");
            StringBuilder sub = new StringBuilder(identity);
            if (!st.category.isEmpty()) {
                sub.append(" - ").append(st.category);
            }
            if (st.createdAt > 0L) {
                sub.append("\nJoined ").append(EveAdminUiChrome.formatDate(st.createdAt));
            }
            if (st.isOnline && st.isPremium) {
                sub.insert(0, "Online • ");
            }
            String badgeText;
            int badgeStyle;
            if (isSel) {
                badgeText = "Selected";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            } else if (st.disabled) {
                badgeText = "Suspended";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else if (st.isPremium) {
                badgeText = "Premium";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE;
            } else if (st.isOnline) {
                badgeText = "Online";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
            } else {
                badgeText = formatLastSeen(st.lastActive);
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
            }
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_STUDENT_ID + i,
                    st,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            st.id,
                            st.displayName,
                            sub.toString(),
                            st.photoUrl,
                            "",
                            -1,
                            badgeText,
                            badgeStyle)));
        }

        if (students.size() >= PAGE_SIZE * currentPage) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_LOAD_MORE,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_download,
                    loadingMore ? "Loading more students..." : "Load More Students",
                    "Showing " + students.size() + " students",
                    null));
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_LOAD_MORE) {
            if (!loadingMore) {
                loadPage(currentPage + 1, true);
            }
        } else if (item.id >= BASE_STUDENT_ID) {
            int idx = item.id - BASE_STUDENT_ID;
            if (idx >= 0 && idx < students.size()) {
                EveAdminModels.AdminStudentItem student = students.get(idx);
                if (!selectedIds.isEmpty()) {
                    EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, student.id);
                    updateList();
                } else {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminStudentDetailFragment(student, this::reload));
                }
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return false;
        int idx = item.id - BASE_STUDENT_ID;
        if (idx < 0 || idx >= students.size()) return false;
        EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, students.get(idx).id);
        updateList();
        return true;
    }

    private void clearMultiSelect() {
        selectedIds.clear();
        EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        updateList();
    }

    private void showCategoryFilterPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<String> values = new ArrayList<>();
        labels.add("All Categories");
        values.add("all");
        for (String cat : knownCategories) {
            labels.add(cat);
            values.add(cat);
        }
        int[] icons = EveAdminDialogUi.uniformIcons(labels.size(), R.drawable.msg_folders);
        icons[0] = R.drawable.msg_list;
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter by Exam Category",
                labels.toArray(new CharSequence[0]),
                icons,
                which -> {
                    currentCategory = values.get(which);
                    loadPage(1, false);
                });
    }

    private void showSortPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] labels = new CharSequence[]{"Last Active", "Newest Joined", "Name (A–Z)"};
        final String[] values = new String[]{SORT_LAST_ACTIVE, SORT_NEWEST_JOINED, SORT_NAME};
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Sort Students",
                labels,
                new int[]{R.drawable.msg_recent, R.drawable.msg_calendar2, R.drawable.msg_list},
                which -> {
                    currentSort = values[which];
                    loadPage(1, false);
                });
    }

    private void confirmBulkStatus(boolean suspend) {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle((suspend ? "Suspend " : "Enable ") + ids.size() + " Students?")
                .setMessage(suspend
                        ? "Suspend login and test access for the selected student accounts? This action is audit logged."
                        : "Restore login and test access for the selected student accounts?")
                .setPositiveButton(suspend ? "Suspend All" : "Enable All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminStudentsFragment.this)
                                    .createSimpleBulletin(
                                            R.raw.contact_check,
                                            (suspend ? "Suspended " : "Enabled ") + count + " student(s)")
                                    .show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminStudentsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk update failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.bulkSetStudentsDisabled(token, ids, suspend)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (suspend) {
            builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        }
        showDialog(builder.create());
    }

    private static String formatLastSeen(long lastActiveMs) {
        if (lastActiveMs <= 0L) return "last seen N/A";
        long diff = Math.max(0L, System.currentTimeMillis() - lastActiveMs);
        long mins = diff / 60_000L;
        if (mins < 60L) return "last seen " + Math.max(1L, mins) + "m ago";
        long hrs = mins / 60L;
        if (hrs < 24L) return "last seen " + hrs + "h ago";
        long days = hrs / 24L;
        if (days < 7L) return "last seen " + days + "d ago";
        return "last seen " + EveAdminUiChrome.formatDate(lastActiveMs);
    }
}
