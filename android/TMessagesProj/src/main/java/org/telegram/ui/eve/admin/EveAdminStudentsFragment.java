package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;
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
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Pack 4 Students Directory:
 *  - Official Telegram ViewPagerFixed + TabsView (All | Online | Premium | Suspended)
 *  - Keyset cursor pagination + indexed search (400ms debounce)
 *  - Filter bottom sheet (Indian+Rajasthan Category, PwD, 5 Smart Segments) + Sort picker
 *  - Live 15s visible-ID presence polling (no fake 5m last_active heuristic, no 5s full-list reload)
 *  - <=100 Multi-Select ActionMode -> Dry-Run Preview -> Atomic Execute -> <=40 Push Chunk -> 10m Undo
 */
public class EveAdminStudentsFragment extends BaseFragment {

    private static final int PAGE_LIMIT = 25;
    private static final int MAX_BULK_SELECTION = 100;
    private static final long SEARCH_DEBOUNCE_MS = 400L;
    private static final long VISIBLE_PRESENCE_POLL_MS = 15_000L;
    private static final int MAX_PUSH_CHUNK = 40;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER = 2;
    private static final int MENU_MORE = 3;
    private static final int MENU_SORT = 10;
    private static final int MENU_MULTI_SELECT = 11;
    private static final int MENU_RELOAD = 12;

    private static final int MODE_BULK_SELECT_ALL = 101;
    private static final int MODE_BULK_PREMIUM = 102;
    private static final int MODE_BULK_ATTEMPTS = 103;
    private static final int MODE_BULK_ENABLE = 104;
    private static final int MODE_BULK_SUSPEND = 105;

    private static final int ID_FILTER_BANNER = 200;
    private static final int ID_LOAD_MORE = 201;
    private static final int BASE_STUDENT_ID = 1000;

    private static final String[] TAB_FILTERS = new String[] { "all", "online", "premium", "suspended" };
    private static final String[][] SMART_SEGMENTS = new String[][] {
            { "", "All Students" },
            { "expiring_7d", "Premium expiring 7d" },
            { "inactive_7d", "Inactive 7+d" },
            { "attempt_locked", "Attempt-locked" },
            { "new_today", "New today" },
            { "category_not_set", "Category not set" }
    };
    private static final String[][] SORT_OPTIONS = new String[][] {
            { "last_active", "Last Active" },
            { "online_first", "Online First" },
            { "newest", "Newest Joined" },
            { "name", "Name A–Z" }
    };
    private static final String[][] PWD_FILTERS = new String[][] {
            { "", "Any" },
            { "true", "PwD: Yes" },
            { "false", "PwD: No" },
            { "unset", "PwD: Unset" }
    };

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> selectedIds = new LinkedHashSet<>();

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EveAdminUiChrome.PagerTabs pagerTabs;
    private ActionBarMenuItem searchItem;
    private SimpleActionBarMenuItem filterItem;
    private SimpleActionBarMenuItem bulkPremItem;

    private boolean isOwner = false;
    private boolean loading = true;
    private boolean loadingMore = false;
    private boolean resumed = false;
    private boolean destroyed = false;
    private boolean actionModeActive = false;

    private String searchQuery = "";
    private int currentTabIdx = 0;
    private String selectedCategory = "";
    private String selectedPwdFilter = "";
    private String selectedSegment = "";
    private String selectedSort = "last_active";
    private String nextCursor = "";
    private boolean hasMore = false;
    private String errorText = "";

    private int totalCount = 0;
    private int onlineCount = 0;
    private int premiumCount = 0;
    private int suspendedCount = 0;
    private int matchingCount = 0;

    private final List<EveAdminModels.AdminStudentItem> students = new ArrayList<>();
    private Runnable pendingSearchRunnable;
    private Runnable presencePollRunnable;
    private int activeRequestEpoch = 0;

    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> loadPage(true));

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        EveAdminModels.DashboardSnapshot cachedSnap = repo.getCachedSnapshot();
        if (cachedSnap != null && cachedSnap.adminProfile != null) {
            isOwner = cachedSnap.adminProfile.isOwner;
        }
        EveAdminRepository.StudentsPageResult cached = repo.getCachedStudentsDefault();
        if (cached != null && !cached.users.isEmpty()) {
            students.clear();
            students.addAll(cached.users);
            totalCount = cached.totalCount;
            onlineCount = cached.onlineCount;
            premiumCount = cached.premiumCount;
            suspendedCount = cached.bannedCount;
            matchingCount = cached.matchingCount;
            nextCursor = cached.nextCursor;
            hasMore = cached.hasMore;
            loading = false;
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
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        schedulePresencePoll();
    }

    @Override
    public void onPause() {
        resumed = false;
        cancelPresencePoll();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        resumed = false;
        cancelPresencePoll();
        if (pendingSearchRunnable != null) {
            handler.removeCallbacks(pendingSearchRunnable);
            pendingSearchRunnable = null;
        }
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider()).setIsSearchField(true);
            searchItem.setSearchFieldHint("Search phone, EV-ID, @user, name");
            searchItem.setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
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
                    String txt = editText.getText() != null ? editText.getText().toString() : "";
                    scheduleSearch(txt);
                }
            });

            filterItem = menu.addItem(MENU_FILTER, R.drawable.msg_list, getResourceProvider());
            filterItem.setContentDescription("Filter Students");

            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.addSubItem(MENU_SORT, R.drawable.msg_list, "Sort Order");
            moreItem.addSubItem(MENU_MULTI_SELECT, R.drawable.msg_select, "Select Multiple (<= 100)");
            moreItem.addSubItem(MENU_RELOAD, R.drawable.msg_retry, "Refresh List");

            // Official Telegram ActionMode bar for <= 100 student bulk operations
            SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            actionMode.addItem(MODE_BULK_SELECT_ALL, R.drawable.msg_select, getResourceProvider()).setContentDescription("Select up to 100");
            bulkPremItem = actionMode.addItem(MODE_BULK_PREMIUM, R.drawable.msg_gift_premium, getResourceProvider());
            bulkPremItem.setContentDescription("Grant Premium (Owner)");
            actionMode.addItem(MODE_BULK_ATTEMPTS, R.drawable.msg_retry, getResourceProvider()).setContentDescription("Grant / Unlock Attempts");
            actionMode.addItem(MODE_BULK_ENABLE, R.drawable.msg_online, getResourceProvider()).setContentDescription("Enable Selected");
            actionMode.addItem(MODE_BULK_SUSPEND, R.drawable.msg_block, getResourceProvider()).setContentDescription("Suspend Selected");
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Students",
                "Directory",
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (actionModeActive) {
                                exitActionMode();
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_FILTER) {
                            showFilterBottomSheet();
                        } else if (id == MENU_SORT) {
                            showSortDialog();
                        } else if (id == MENU_MULTI_SELECT) {
                            enterActionMode(null);
                        } else if (id == MENU_RELOAD) {
                            loadPage(true);
                        } else if (id == MODE_BULK_SELECT_ALL) {
                            selectUpToLimitFromLoaded();
                        } else if (id == MODE_BULK_PREMIUM) {
                            openBulkActionConfig("grant_premium");
                        } else if (id == MODE_BULK_ATTEMPTS) {
                            openBulkActionConfig("grant_attempts");
                        } else if (id == MODE_BULK_ENABLE) {
                            openBulkActionConfig("enable");
                        } else if (id == MODE_BULK_SUSPEND) {
                            openBulkActionConfig("suspend");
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
                false,
                Theme.key_windowBackgroundWhite,
                buildTabLabels(),
                currentTabIdx,
                (tabIdx, items, adapter) -> fillTabItems(tabIdx, items, adapter),
                (tabIdx, item, view, pos, x, y) -> {
                    currentTabIdx = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    onClick(item, view, pos, x, y);
                },
                (tabIdx, item, view, pos, x, y) -> {
                    currentTabIdx = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    if (item != null && item.object instanceof EveAdminModels.AdminStudentItem) {
                        EveAdminModels.AdminStudentItem st = (EveAdminModels.AdminStudentItem) item.object;
                        if (!actionModeActive) {
                            enterActionMode(st);
                        } else {
                            toggleStudentSelection(st.id);
                        }
                        return true;
                    }
                    return false;
                },
                idx -> {
                    if (idx == null || idx == currentTabIdx) return;
                    currentTabIdx = idx;
                    listView = pagerTabs.getActiveListView();
                    loadPage(true);
                }
        );
        listView = pagerTabs.getActiveListView();

        for (UniversalRecyclerView lv : pagerTabs.listViews) {
            if (lv == null) continue;
            lv.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                    if (dy <= 0 || loading || loadingMore || !hasMore) return;
                    LinearLayoutManager lm = recyclerView.getLayoutManager() instanceof LinearLayoutManager
                            ? (LinearLayoutManager) recyclerView.getLayoutManager() : null;
                    if (lm == null) return;
                    int totalItems = lm.getItemCount();
                    int lastVisible = lm.findLastVisibleItemPosition();
                    if (totalItems > 0 && lastVisible >= totalItems - 5) {
                        loadPage(false);
                    }
                }
            });
        }

        fragmentView = chrome.rootView;
        updateHeader();
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    private String[] buildTabLabels() {
        return new String[] {
                "All (" + totalCount + ")",
                "Online (" + onlineCount + ")",
                "Premium (" + premiumCount + ")",
                "Suspended (" + suspendedCount + ")"
        };
    }

    private void scheduleSearch(String raw) {
        String trimmed = raw != null ? raw.trim() : "";
        if (trimmed.equals(searchQuery)) return;
        searchQuery = trimmed;
        if (pendingSearchRunnable != null) {
            handler.removeCallbacks(pendingSearchRunnable);
        }
        pendingSearchRunnable = () -> {
            if (!destroyed) {
                loadPage(true);
            }
        };
        handler.postDelayed(pendingSearchRunnable, SEARCH_DEBOUNCE_MS);
    }

    private void loadPage(boolean reset) {
        if (destroyed) return;
        if (!reset && (loadingMore || !hasMore || TextUtils.isEmpty(nextCursor))) {
            return;
        }
        final int requestEpoch = ++activeRequestEpoch;
        if (reset) {
            loading = students.isEmpty();
            loadingMore = false;
            nextCursor = "";
            errorText = "";
        } else {
            loadingMore = true;
        }
        updateList();

        final String filter = TAB_FILTERS[Math.max(0, Math.min(currentTabIdx, TAB_FILTERS.length - 1))];
        final String reqCursor = reset ? null : nextCursor;
        EveAdminRepository.ResultCallback<EveAdminRepository.StudentsPageResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminRepository.StudentsPageResult>() {
                    @Override
                    public void onSuccess(EveAdminRepository.StudentsPageResult data) {
                        if (destroyed || requestEpoch != activeRequestEpoch) return;
                        loading = false;
                        loadingMore = false;
                        errorText = "";

                        if (reset) {
                            students.clear();
                        }
                        if (data != null && data.users != null) {
                            students.addAll(data.users);
                            totalCount = data.totalCount;
                            onlineCount = data.onlineCount;
                            premiumCount = data.premiumCount;
                            suspendedCount = data.bannedCount;
                            matchingCount = data.matchingCount;
                            nextCursor = data.nextCursor;
                            hasMore = data.hasMore;
                        }
                        if (pagerTabs != null) {
                            pagerTabs.setTabs(buildTabLabels(), currentTabIdx);
                        }
                        updateHeader();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed || requestEpoch != activeRequestEpoch) return;
                        loading = false;
                        loadingMore = false;
                        errorText = !TextUtils.isEmpty(message) ? message : "Could not load students.";
                        if (!students.isEmpty()) {
                            BulletinFactory.of(EveAdminStudentsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateHeader();
                        updateList();
                    }
                };

        repo.runWithAdminToken(cb, token -> {
            if (!isOwner) {
                try {
                    EveAdminModels.AdminProfile me = repo.fetchAdminMe(token);
                    if (me != null) isOwner = me.isOwner;
                } catch (Throwable ignored) {
                }
            }
            EveAdminRepository.StudentsPageResult res = repo.searchStudentsCursor(
                    token, searchQuery, filter, selectedSegment, selectedCategory,
                    selectedPwdFilter, selectedSort, reqCursor, PAGE_LIMIT);
            repo.postSuccess(cb, res);
        });
    }

    private void schedulePresencePoll() {
        cancelPresencePoll();
        if (!resumed || destroyed) return;
        presencePollRunnable = () -> {
            if (!resumed || destroyed) return;
            pollVisiblePresence();
            if (resumed && !destroyed) {
                handler.postDelayed(presencePollRunnable, VISIBLE_PRESENCE_POLL_MS);
            }
        };
        handler.postDelayed(presencePollRunnable, VISIBLE_PRESENCE_POLL_MS);
    }

    private void cancelPresencePoll() {
        if (presencePollRunnable != null) {
            handler.removeCallbacks(presencePollRunnable);
            presencePollRunnable = null;
        }
    }

    private void pollVisiblePresence() {
        if (destroyed || students.isEmpty() || loading) return;
        List<String> visibleIds = collectVisibleStudentIds();
        if (visibleIds.isEmpty()) return;

        EveAdminRepository.ResultCallback<EveAdminModels.StudentsPresenceResult> cb = new EveAdminRepository.ResultCallback<EveAdminModels.StudentsPresenceResult>() {
            @Override
            public void onSuccess(EveAdminModels.StudentsPresenceResult data) {
                if (destroyed || data == null) return;
                boolean changed = false;
                for (int i = 0; i < students.size(); i++) {
                    EveAdminModels.AdminStudentItem st = students.get(i);
                    if (!visibleIds.contains(st.id)) continue;
                    boolean live = !st.disabled && data.onlineIds.contains(st.id);
                    if (st.isOnline != live) {
                        students.set(i, st.withOnline(live));
                        changed = true;
                    }
                }
                if (data.totalCount > 0 || data.onlineCount != onlineCount) {
                    totalCount = data.totalCount;
                    onlineCount = data.onlineCount;
                    premiumCount = data.premiumCount;
                    suspendedCount = data.bannedCount;
                    if (pagerTabs != null) {
                        pagerTabs.setTabs(buildTabLabels(), currentTabIdx);
                    }
                    updateHeader();
                    changed = true;
                }
                if (changed && listView != null && listView.adapter != null) {
                    listView.adapter.update(false);
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                // Presence poll failure is intentionally non-fatal
            }
        };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.StudentsPresenceResult res = repo.fetchVisiblePresence(token, visibleIds);
            repo.postSuccess(cb, res);
        });
    }

    private List<String> collectVisibleStudentIds() {
        List<String> ids = new ArrayList<>();
        if (students.isEmpty()) return ids;
        int start = 0;
        int end = Math.min(students.size(), 40);
        if (listView != null && listView.getLayoutManager() instanceof LinearLayoutManager && listView.adapter != null) {
            LinearLayoutManager lm = (LinearLayoutManager) listView.getLayoutManager();
            int first = Math.max(0, lm.findFirstVisibleItemPosition());
            int last = Math.min(listView.adapter.getItemCount() - 1, lm.findLastVisibleItemPosition());
            if (last >= first) {
                for (int pos = first; pos <= last && ids.size() < 100; pos++) {
                    UItem u = listView.adapter.getItem(pos);
                    if (u != null && u.object instanceof EveAdminModels.AdminStudentItem) {
                        ids.add(((EveAdminModels.AdminStudentItem) u.object).id);
                    }
                }
            }
        }
        if (ids.isEmpty()) {
            for (int i = start; i < end && ids.size() < 100; i++) {
                ids.add(students.get(i).id);
            }
        }
        return ids;
    }

    private void updateHeader() {
        if (simpleActionBar == null) return;
        int activeFilters = countActiveFilters();
        simpleActionBar.setTitle(activeFilters > 0 ? "Students (" + activeFilters + " filters)" : "Students");
        if (actionModeActive) {
            int maxSel = Math.min(MAX_BULK_SELECTION, Math.max(students.size(), matchingCount));
            simpleActionBar.setSubtitle(selectedIds.size() + " of " + maxSel + " selected");
        } else if (!TextUtils.isEmpty(errorText) && students.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else if (activeFilters > 0 || !searchQuery.isEmpty()) {
            simpleActionBar.setSubtitle(matchingCount + " matching • " + formatSortLabel(selectedSort));
        } else {
            simpleActionBar.setSubtitle(totalCount + " total • " + formatSortLabel(selectedSort));
        }
        if (bulkPremItem != null) {
            bulkPremItem.setVisibility(isOwner ? View.VISIBLE : View.GONE);
        }
    }

    private int countActiveFilters() {
        int c = 0;
        if (!TextUtils.isEmpty(selectedCategory)) c++;
        if (!TextUtils.isEmpty(selectedPwdFilter)) c++;
        if (!TextUtils.isEmpty(selectedSegment)) c++;
        return c;
    }

    private static String formatSortLabel(String sort) {
        for (String[] opt : SORT_OPTIONS) {
            if (opt[0].equals(sort)) return opt[1];
        }
        return "Last Active";
    }

    private static String formatSegmentLabel(String seg) {
        for (String[] opt : SMART_SEGMENTS) {
            if (opt[0].equals(seg)) return opt[1];
        }
        return seg;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillTabItems(currentTabIdx, items, adapter);
    }

    private void fillTabItems(int tabIdx, ArrayList<UItem> items, UniversalAdapter adapter) {
        if (tabIdx != currentTabIdx) {
            if (loading && students.isEmpty()) {
                for (int i = 0; i < 6; i++) {
                    items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
                }
            }
            return;
        }
        if (countActiveFilters() > 0) {
            StringBuilder activeSummary = new StringBuilder();
            if (!TextUtils.isEmpty(selectedSegment)) {
                activeSummary.append(formatSegmentLabel(selectedSegment));
            }
            if (!TextUtils.isEmpty(selectedCategory)) {
                if (activeSummary.length() > 0) activeSummary.append(" • ");
                activeSummary.append(selectedCategory);
            }
            if (!TextUtils.isEmpty(selectedPwdFilter)) {
                if (activeSummary.length() > 0) activeSummary.append(" • ");
                for (String[] pf : PWD_FILTERS) {
                    if (pf[0].equals(selectedPwdFilter)) activeSummary.append(pf[1]);
                }
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_FILTER_BANNER,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_close,
                    "Filters: " + activeSummary,
                    "Tap to clear active filters",
                    "Clear"));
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

        items.add(UItem.asHeader(actionModeActive
                ? ("Select up to 100 matching students (" + selectedIds.size() + " selected)")
                : ("Students (" + students.size() + (hasMore ? "+" : "") + ")")));

        for (int i = 0; i < students.size(); i++) {
            EveAdminModels.AdminStudentItem st = students.get(i);
            String badgeText;
            int badgeStyle;
            if (st.disabled) {
                badgeText = "SUSPENDED";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else if (st.isPremium) {
                badgeText = st.premiumIsLifetime ? "LIFETIME" : "PRO";
                badgeStyle = st.premiumIsLifetime
                        ? EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE
                        : EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
            } else {
                badgeText = "FREE";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
            }

            // Identity priority: @username -> maskedPhone -> eveId -> email -> "Student"
            String identity;
            if (!TextUtils.isEmpty(st.username)) {
                identity = "@" + st.username;
            } else if (!TextUtils.isEmpty(st.maskedPhone)) {
                identity = st.maskedPhone;
            } else if (!TextUtils.isEmpty(st.eveId)) {
                identity = st.eveId;
            } else if (!TextUtils.isEmpty(st.email)) {
                identity = st.email;
            } else {
                identity = "Student";
            }

            String catPwd = EveUserProfile.formatCategoryWithPwd(st.category, st.pwd);
            String joined = st.createdAt > 0L ? ("Joined " + EveAdminUiChrome.formatDate(st.createdAt)) : "";
            StringBuilder line2 = new StringBuilder(identity);
            if (!TextUtils.isEmpty(catPwd)) line2.append(" • ").append(catPwd);
            if (!TextUtils.isEmpty(joined)) line2.append(" • ").append(joined);

            boolean isSelected = actionModeActive && selectedIds.contains(st.id);
            EveAdminUiChrome.AvatarRowCell.Payload payload = new EveAdminUiChrome.AvatarRowCell.Payload(
                    st.id,
                    st.displayName,
                    line2.toString(),
                    st.photoUrl,
                    isSelected ? ("✓ " + badgeText) : badgeText,
                    isSelected ? EveAdminUiChrome.AvatarRowCell.BADGE_BLUE : badgeStyle,
                    st.isOnline && !st.disabled,
                    isSelected
            );
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(BASE_STUDENT_ID + i, st, payload));
        }

        if (hasMore) {
            if (loadingMore) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            } else {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_LOAD_MORE,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_recent,
                        "Load More Students",
                        "Cursor pagination • next " + PAGE_LIMIT,
                        null));
            }
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_FILTER_BANNER) {
            selectedCategory = "";
            selectedPwdFilter = "";
            selectedSegment = "";
            loadPage(true);
        } else if (item.id == ID_LOAD_MORE) {
            loadPage(false);
        } else if (item.object instanceof EveAdminModels.AdminStudentItem) {
            EveAdminModels.AdminStudentItem st = (EveAdminModels.AdminStudentItem) item.object;
            if (actionModeActive) {
                toggleStudentSelection(st.id);
            } else {
                EveAdminUiChrome.safePresentFragment(this, EveAdminStudentDetailFragment.forDirectory(st, this));
            }
        }
    }

    private void updateList() {
        if (pagerTabs != null) {
            listView = pagerTabs.getActiveListView();
            pagerTabs.updateAll(EveAdminUiChrome.shouldAnimateListUpdates(this));
            if (!loading && students.isEmpty() && !TextUtils.isEmpty(errorText)) {
                pagerTabs.showEmptyState(currentTabIdx, "Couldn't Load Students", errorText,
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS, "Retry", () -> loadPage(true));
            } else if (!loading && students.isEmpty()) {
                pagerTabs.showEmptyState(
                        currentTabIdx,
                        "No Matching Students",
                        countActiveFilters() > 0 || !searchQuery.isEmpty()
                                ? "Try clearing your search or category/segment filters."
                                : "No students have registered yet.",
                        StickerEmptyView.STICKER_TYPE_SEARCH,
                        countActiveFilters() > 0 ? "Clear Filters" : null,
                        countActiveFilters() > 0 ? () -> {
                            selectedCategory = "";
                            selectedPwdFilter = "";
                            selectedSegment = "";
                            loadPage(true);
                        } : null);
            } else {
                pagerTabs.hideEmptyState(currentTabIdx);
            }
        }
    }

    public void onStudentMutated(@Nullable EveAdminModels.AdminStudentItem updated) {
        if (updated != null && !TextUtils.isEmpty(updated.id)) {
            for (int i = 0; i < students.size(); i++) {
                if (updated.id.equals(students.get(i).id)) {
                    students.set(i, updated);
                    break;
                }
            }
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(false);
            }
        }
        loadPage(true);
    }

    private void enterActionMode(@Nullable EveAdminModels.AdminStudentItem initial) {
        actionModeActive = true;
        selectedIds.clear();
        if (initial != null && !TextUtils.isEmpty(initial.id)) {
            selectedIds.add(initial.id);
        }
        if (simpleActionBar != null) {
            simpleActionBar.showActionMode();
        }
        updateActionModeTitle();
        updateList();
    }

    private void exitActionMode() {
        actionModeActive = false;
        selectedIds.clear();
        if (simpleActionBar != null) {
            simpleActionBar.hideActionMode();
        }
        updateHeader();
        updateList();
    }

    private void toggleStudentSelection(String studentId) {
        if (TextUtils.isEmpty(studentId)) return;
        if (selectedIds.contains(studentId)) {
            selectedIds.remove(studentId);
        } else {
            if (selectedIds.size() >= MAX_BULK_SELECTION) {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Max 100 students per bulk action.").show();
                return;
            }
            selectedIds.add(studentId);
        }
        updateActionModeTitle();
        updateList();
    }

    private void selectUpToLimitFromLoaded() {
        selectedIds.clear();
        for (int i = 0; i < students.size() && selectedIds.size() < MAX_BULK_SELECTION; i++) {
            selectedIds.add(students.get(i).id);
        }
        updateActionModeTitle();
        updateList();
    }

    private void updateActionModeTitle() {
        updateHeader();
        if (simpleActionBar != null && actionModeActive) {
            int denom = Math.min(MAX_BULK_SELECTION, Math.max(students.size(), matchingCount));
            String titleTxt = selectedIds.size() + " of " + denom + " selected";
            String subTxt = "Select up to 100 matching students";
            simpleActionBar.setTitle(titleTxt);
            simpleActionBar.setSubtitle(subTxt);
            simpleActionBar.setActionModeTitle(titleTxt, false);
            simpleActionBar.setActionModeSubtitle(subTxt, false);
        }
    }

    private void showSortDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String[] labels = new String[SORT_OPTIONS.length];
        for (int i = 0; i < SORT_OPTIONS.length; i++) labels[i] = SORT_OPTIONS[i][1];
        AlertDialog dialog = new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Sort Students By")
                .setItems(labels, (d, which) -> {
                    if (which >= 0 && which < SORT_OPTIONS.length) {
                        selectedSort = SORT_OPTIONS[which][0];
                        loadPage(true);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
    }

    private void showFilterBottomSheet() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        final String[] draftCategory = new String[] { selectedCategory };
        final String[] draftPwd = new String[] { selectedPwdFilter };
        final String[] draftSegment = new String[] { selectedSegment };

        BottomSheet.Builder builder = new BottomSheet.Builder(activity, false, rp);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(8), AndroidUtilities.dp(16), AndroidUtilities.dp(16));

        addSheetSectionTitle(activity, content, "Smart Segments", rp);
        List<CheckBox2> segBoxes = new ArrayList<>();
        for (String[] seg : SMART_SEGMENTS) {
            final String code = seg[0];
            LinearLayout row = makeRadioOptionRow(activity, seg[1], code.equals(draftSegment[0]), rp, box -> {
                draftSegment[0] = code;
                for (int i = 0; i < SMART_SEGMENTS.length; i++) {
                    segBoxes.get(i).setChecked(SMART_SEGMENTS[i][0].equals(code), true);
                }
            });
            segBoxes.add((CheckBox2) row.getTag());
            content.addView(row);
        }

        addSheetSectionTitle(activity, content, "Reservation Category", rp);
        String[] catOptions = new String[EveUserProfile.CANONICAL_CATEGORIES.length + 1];
        catOptions[0] = "";
        System.arraycopy(EveUserProfile.CANONICAL_CATEGORIES, 0, catOptions, 1, EveUserProfile.CANONICAL_CATEGORIES.length);
        List<CheckBox2> catBoxes = new ArrayList<>();
        for (String cat : catOptions) {
            final String label = TextUtils.isEmpty(cat) ? "All Categories" : cat;
            LinearLayout row = makeRadioOptionRow(activity, label, cat.equals(draftCategory[0]), rp, box -> {
                draftCategory[0] = cat;
                for (int i = 0; i < catOptions.length; i++) {
                    catBoxes.get(i).setChecked(catOptions[i].equals(cat), true);
                }
            });
            catBoxes.add((CheckBox2) row.getTag());
            content.addView(row);
        }

        addSheetSectionTitle(activity, content, "PwD Flag", rp);
        List<CheckBox2> pwdBoxes = new ArrayList<>();
        for (String[] pf : PWD_FILTERS) {
            final String code = pf[0];
            LinearLayout row = makeRadioOptionRow(activity, pf[1], code.equals(draftPwd[0]), rp, box -> {
                draftPwd[0] = code;
                for (int i = 0; i < PWD_FILTERS.length; i++) {
                    pwdBoxes.get(i).setChecked(PWD_FILTERS[i][0].equals(code), true);
                }
            });
            pwdBoxes.add((CheckBox2) row.getTag());
            content.addView(row);
        }

        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setPadding(0, AndroidUtilities.dp(14), 0, AndroidUtilities.dp(4));

        TextView resetBtn = makeSheetButton(activity, "Reset", Theme.getColor(Theme.key_dialogTextBlack, rp),
                Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.14f));
        TextView applyBtn = makeSheetButton(activity, "Apply Filters", Theme.getColor(Theme.key_featuredStickers_buttonText, rp),
                Theme.getColor(Theme.key_featuredStickers_addButton, rp));

        footer.addView(resetBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 8, 0));
        footer.addView(applyBtn, LayoutHelper.createLinear(0, 44, 1f, 8, 0, 0, 0));
        content.addView(footer);

        ScrollView sv = new ScrollView(activity);
        sv.addView(content);
        builder.setCustomView(sv);
        BottomSheet sheet = builder.create();
        resetBtn.setOnClickListener(v -> {
            selectedCategory = "";
            selectedPwdFilter = "";
            selectedSegment = "";
            sheet.dismiss();
            loadPage(true);
        });
        applyBtn.setOnClickListener(v -> {
            selectedCategory = draftCategory[0];
            selectedPwdFilter = draftPwd[0];
            selectedSegment = draftSegment[0];
            sheet.dismiss();
            loadPage(true);
        });
        showDialog(sheet);
    }

    private static void addSheetSectionTitle(Context ctx, LinearLayout parent, String text, Theme.ResourcesProvider rp) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        tv.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(12), AndroidUtilities.dp(4), AndroidUtilities.dp(4));
        parent.addView(tv);
    }

    private interface BoxClick {
        void onClick(CheckBox2 box);
    }

    private static LinearLayout makeRadioOptionRow(Context ctx, String label, boolean checked, Theme.ResourcesProvider rp, BoxClick onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(9), AndroidUtilities.dp(8), AndroidUtilities.dp(9));
        row.setBackground(Theme.getSelectorDrawable(false));

        CheckBox2 radio = new CheckBox2(ctx, 20, rp);
        radio.setDrawUnchecked(true);
        radio.setDrawBackgroundAsArc(10);
        radio.setColor(Theme.key_radioBackgroundChecked, Theme.key_radioBackground, Theme.key_checkboxCheck);
        radio.setChecked(checked, false);
        row.addView(radio, LayoutHelper.createLinear(24, 24, 0, 0, 12, 0));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        tv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        row.addView(tv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        row.setTag(radio);
        row.setOnClickListener(v -> onClick.onClick(radio));
        return row;
    }

    private static TextView makeSheetButton(Context ctx, String text, int textColor, int bgColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(textColor);
        tv.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10), bgColor));
        return tv;
    }

    private void openBulkActionConfig(String action) {
        if (selectedIds.isEmpty()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Select at least 1 student first.").show();
            return;
        }
        if ("grant_premium".equals(action) && !isOwner) {
            BulletinFactory.of(this).createErrorBulletin("Bulk Premium grants are restricted to Owner / Super-Admin.").show();
            return;
        }
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        if ("grant_premium".equals(action)) {
            EditText planInput = EveAdminDialogUi.addField(activity, form, "Plan Name", "Premium Pro", InputType.TYPE_CLASS_TEXT, rp);
            EditText daysInput = EveAdminDialogUi.addField(activity, form, "Duration (Days, 1–3650)", "30", InputType.TYPE_CLASS_NUMBER, rp);
            TextCheckCell lifetimeCheck = new TextCheckCell(activity, rp);
            lifetimeCheck.setTextAndCheck("Lifetime Grant (Permanent)", false, false);
            form.addView(lifetimeCheck);
            final boolean[] isLife = new boolean[] { false };
            lifetimeCheck.setOnClickListener(v -> {
                isLife[0] = !isLife[0];
                lifetimeCheck.setChecked(isLife[0]);
                daysInput.setEnabled(!isLife[0]);
            });
            showDialog(new AlertDialog.Builder(activity, rp)
                    .setTitle("Bulk Grant Premium (" + selectedIds.size() + " selected)")
                    .setView(EveAdminDialogUi.wrapScroll(activity, form))
                    .setPositiveButton("Preview Dry-Run", (d, w) -> {
                        JSONObject params = new JSONObject();
                        try {
                            params.put("planName", EveAdminDialogUi.text(planInput));
                            params.put("isLifetime", isLife[0]);
                            if (isLife[0]) {
                                params.put("confirmLifetime", true);
                            } else {
                                int days = Integer.parseInt(EveAdminDialogUi.text(daysInput));
                                params.put("durationDays", days);
                            }
                        } catch (Exception ex) {
                            BulletinFactory.of(this).createErrorBulletin("Enter valid duration days (1–3650).").show();
                            return;
                        }
                        runBulkPreview("grant_premium", params, isLife[0]);
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        } else if ("grant_attempts".equals(action)) {
            TextCheckCell addModeCheck = new TextCheckCell(activity, rp);
            addModeCheck.setTextAndCheck("Add Bonus Attempts (+1 to +20)", false, false);
            form.addView(addModeCheck);
            final boolean[] addMode = new boolean[] { false };
            EditText bonusInput = EveAdminDialogUi.addField(activity, form, "Bonus Attempts (when adding)", "2", InputType.TYPE_CLASS_NUMBER, rp);
            bonusInput.setEnabled(false);
            EditText examIdInput = EveAdminDialogUi.addField(activity, form, "Exam ID (blank = All Exams)", "", InputType.TYPE_CLASS_TEXT, rp);
            addModeCheck.setOnClickListener(v -> {
                addMode[0] = !addMode[0];
                addModeCheck.setChecked(addMode[0]);
                bonusInput.setEnabled(addMode[0]);
            });
            showDialog(new AlertDialog.Builder(activity, rp)
                    .setTitle("Bulk Attempts (" + selectedIds.size() + " selected)")
                    .setView(EveAdminDialogUi.wrapScroll(activity, form))
                    .setPositiveButton("Preview Dry-Run", (d, w) -> {
                        JSONObject params = new JSONObject();
                        try {
                            params.put("mode", addMode[0] ? "add" : "unlock");
                            if (addMode[0]) {
                                int bonus = Integer.parseInt(EveAdminDialogUi.text(bonusInput));
                                if (bonus < 1 || bonus > 20) throw new IllegalArgumentException();
                                params.put("bonusCount", bonus);
                            }
                            String eid = EveAdminDialogUi.text(examIdInput);
                            if (!eid.isEmpty()) params.put("examId", eid);
                        } catch (Exception ex) {
                            BulletinFactory.of(this).createErrorBulletin("Bonus attempts must be between 1 and 20.").show();
                            return;
                        }
                        runBulkPreview("grant_attempts", params, false);
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        } else if ("suspend".equals(action)) {
            EditText reasonInput = EveAdminDialogUi.addField(activity, form, "Suspension Reason (shown to student)", "",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, rp);
            showDialog(new AlertDialog.Builder(activity, rp)
                    .setTitle("Bulk Suspend (" + selectedIds.size() + " selected)")
                    .setView(EveAdminDialogUi.wrapScroll(activity, form))
                    .setPositiveButton("Preview Dry-Run", (d, w) -> {
                        String reason = EveAdminDialogUi.text(reasonInput);
                        if (reason.length() < 3) {
                            BulletinFactory.of(this).createErrorBulletin("Enter a clear suspension reason (min 3 chars).").show();
                            return;
                        }
                        JSONObject params = new JSONObject();
                        try {
                            params.put("reason", reason);
                        } catch (Exception ignored) {
                        }
                        runBulkPreview("suspend", params, false);
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        } else {
            runBulkPreview("enable", new JSONObject(), false);
        }
    }

    private void runBulkPreview(String action, JSONObject params, boolean isLifetime) {
        final List<String> idsSnapshot = new ArrayList<>(selectedIds);
        EveAdminRepository.ResultCallback<EveAdminModels.BulkPreviewResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.BulkPreviewResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.BulkPreviewResult preview) {
                        if (destroyed || getParentActivity() == null) return;
                        showBulkPreviewConfirmDialog(preview, isLifetime);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminStudentsFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Bulk preview failed.")
                                .show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.BulkPreviewResult res = repo.previewBulkStudents(token, idsSnapshot, action, params);
            repo.postSuccess(cb, res);
        });
    }

    private void showBulkPreviewConfirmDialog(EveAdminModels.BulkPreviewResult preview, boolean isLifetime) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        TextView summaryTv = new TextView(activity);
        summaryTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        summaryTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        StringBuilder details = new StringBuilder();
        details.append("Requested: ").append(preview.totalRequested)
                .append("\nEligible: ").append(preview.eligibleCount)
                .append("  •  Skipped: ").append(preview.skippedCount);

        int shownItems = 0;
        for (EveAdminModels.BulkPreviewItem item : preview.items) {
            if (shownItems >= 8) break;
            if (!item.eligible) {
                details.append("\n• Skip ").append(item.displayName).append(": ").append(item.skipReason);
                shownItems++;
            } else if ("grant_premium".equals(preview.action)) {
                details.append("\n• ").append(item.displayName).append(" → ")
                        .append(item.newLifetime ? "Lifetime" : EveAdminUiChrome.formatDate(item.newExpiresAt));
                shownItems++;
            }
        }
        summaryTv.setText(details.toString());
        form.addView(summaryTv);

        final boolean[] notifyFlag = new boolean[] { preview.notifyDefault };
        TextCheckCell notifyCheck = new TextCheckCell(activity, rp);
        notifyCheck.setTextAndCheck("Send In-App & Push Notification", notifyFlag[0], false);
        notifyCheck.setOnClickListener(v -> {
            notifyFlag[0] = !notifyFlag[0];
            notifyCheck.setChecked(notifyFlag[0]);
        });
        form.addView(notifyCheck);

        EditText titleInput = EveAdminDialogUi.addField(activity, form, "Notification Title", preview.notifyTitle, InputType.TYPE_CLASS_TEXT, rp);
        EditText msgInput = EveAdminDialogUi.addField(activity, form, "Notification Message", preview.notifyMessage,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, rp);

        final boolean[] confirmedLife = new boolean[] { !isLifetime };
        if (isLifetime) {
            TextCheckCell confirmLifeCell = new TextCheckCell(activity, rp);
            confirmLifeCell.setTextAndCheck("I confirm permanent Lifetime grant", false, false);
            confirmLifeCell.setOnClickListener(v -> {
                confirmedLife[0] = !confirmedLife[0];
                confirmLifeCell.setChecked(confirmedLife[0]);
            });
            form.addView(confirmLifeCell);
        }

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Confirm Bulk Action")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Execute (" + preview.eligibleCount + ")", (d, w) -> {
                    if (preview.eligibleCount == 0) {
                        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "No eligible students to update.").show();
                        return;
                    }
                    if (!confirmedLife[0]) {
                        BulletinFactory.of(this).createErrorBulletin("Confirm permanent Lifetime grant checkbox first.").show();
                        return;
                    }
                    executeBulkBatch(preview.previewId, notifyFlag[0],
                            EveAdminDialogUi.text(titleInput), EveAdminDialogUi.text(msgInput), isLifetime);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void executeBulkBatch(String previewId, boolean notify, String notifyTitle, String notifyMessage, boolean confirmLifetime) {
        final String idempotencyKey = UUID.randomUUID().toString();
        EveAdminRepository.ResultCallback<EveAdminModels.BulkExecuteResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.BulkExecuteResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.BulkExecuteResult result) {
                        if (destroyed) return;
                        exitActionMode();
                        loadPage(true);
                        if (result == null) return;
                        String text = "Applied " + result.appliedCount + " • Skipped " + result.skippedCount;
                        BulletinFactory.of(EveAdminStudentsFragment.this)
                                .createSimpleBulletin(
                                        R.raw.contact_check,
                                        text,
                                        "10-minute ledger undo available",
                                        "Undo",
                                        () -> undoBulkBatch(result.batchId))
                                .show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminStudentsFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Bulk execute failed.")
                                .show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.BulkExecuteResult execRes = repo.executeBulkStudents(
                    token, previewId, idempotencyKey, notify, notifyTitle, notifyMessage, confirmLifetime);
            if (execRes != null && execRes.pushPendingIds != null && !execRes.pushPendingIds.isEmpty()) {
                for (int i = 0; i < execRes.pushPendingIds.size(); i += MAX_PUSH_CHUNK) {
                    List<String> chunk = execRes.pushPendingIds.subList(i, Math.min(i + MAX_PUSH_CHUNK, execRes.pushPendingIds.size()));
                    try {
                        repo.dispatchBulkPushChunk(token, execRes.batchId, chunk, execRes.notifyTitle, execRes.notifyMessage);
                    } catch (Throwable ignored) {
                        // Best-effort push chunk must never fail committed batch
                    }
                }
            }
            repo.postSuccess(cb, execRes);
        });
    }

    private void undoBulkBatch(String batchId) {
        if (TextUtils.isEmpty(batchId)) return;
        EveAdminRepository.ResultCallback<EveAdminModels.BulkUndoResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.BulkUndoResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.BulkUndoResult result) {
                        if (destroyed) return;
                        loadPage(true);
                        int rev = result != null ? result.undoneCount : 0;
                        int sk = result != null ? result.skippedCount : 0;
                        BulletinFactory.of(EveAdminStudentsFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, "Undid " + rev + (sk > 0 ? " (" + sk + " protected)" : ""))
                                .show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminStudentsFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Could not undo bulk batch.")
                                .show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.undoBulkBatch(token, batchId)));
    }
}
