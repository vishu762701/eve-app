package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Phone-first cursor-paginated Premium Subscribers directory with server-side
 * search (Phone/EV-ID/@username/Name/Email), status filter, sort, multi-grant
 * badges, scoped Grant dialog, Extend, Revoke, and Open Student 360.
 */
public class EveAdminPremiumUsersFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER = 2;
    private static final int MENU_SORT = 3;
    private static final int MENU_GRANT = 4;

    private static final String FILTER_ALL = "ALL";
    private static final String FILTER_ACTIVE = "ACTIVE";
    private static final String FILTER_EXPIRING = "EXPIRING";
    private static final String FILTER_EXPIRED = "EXPIRED";
    private static final String FILTER_REVOKED = "REVOKED";

    private static final String SORT_EXPIRY = "EXPIRY";
    private static final String SORT_NEWEST = "NEWEST";
    private static final String SORT_NAME = "NAME";

    private static final int PAGE_SIZE = 50;
    private static final int ID_RETRY = 101;
    private static final int ID_GRANT_ACTION = 102;
    private static final int ID_LOAD_MORE = 104;
    private static final int BASE_USER_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Handler searchDebounceHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingSearchRunnable;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private boolean loading = true;
    private boolean loadingMore = false;
    private boolean hasMore = false;
    private boolean destroyed = false;
    @Nullable private String nextCursor = null;
    private String errorText = "";
    private String searchQuery = "";
    private String statusFilter = FILTER_ALL;
    private String sortMode = SORT_EXPIRY;
    private final List<EveAdminRevenueModels.EnrichedSubscriberItem> subscribers = new ArrayList<>();
    private final EveAdminUiChrome.AutoSyncController autoSync =
            new EveAdminUiChrome.AutoSyncController(() -> reload(true));
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> reload(true));

    @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
    @Override protected boolean useSimpleActionBar() { return true; }
    @Override protected boolean useFadeDrawableForActionBar() { return false; }
    @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
    @Override public boolean isSupportEdgeToEdge() { return true; }
    @Override public boolean drawEdgeNavigationBar() { return false; }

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
                this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                "Premium Subscribers", "Loading...", false,
                this::fillItems, this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) finishFragment();
                        else if (id == MENU_FILTER) showFilterPicker();
                        else if (id == MENU_SORT) showSortPicker();
                        else if (id == MENU_GRANT) showGrantDialog(null);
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
                        @Override public void onSearchExpand() {}
                        @Override public void onSearchCollapse() { scheduleSearch(""); }
                        @Override public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString() : "";
                            scheduleSearch(next);
                        }
                    });
            searchItem.setSearchFieldHint("Phone, EV-ID, @username, name, or email");
            menu.addItem(MENU_FILTER, R.drawable.menu_tag_filter, getResourceProvider());
            menu.addItem(MENU_SORT, R.drawable.menu_sort_date, getResourceProvider());
            menu.addItem(MENU_GRANT, R.drawable.msg_add, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    private void scheduleSearch(String query) {
        String clean = query != null ? query.trim() : "";
        if (clean.equals(searchQuery)) return;
        searchQuery = clean;
        if (pendingSearchRunnable != null) {
            searchDebounceHandler.removeCallbacks(pendingSearchRunnable);
        }
        pendingSearchRunnable = () -> reload(true);
        searchDebounceHandler.postDelayed(pendingSearchRunnable, 300L);
    }

    @Override public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override public void onResume() {
        super.onResume();
        if (!initialRefreshGate.isWaitingForInitialTransition()) autoSync.onResume();
    }

    @Override public void onPause() {
        autoSync.onPause();
        super.onPause();
    }

    @Override public void onFragmentDestroy() {
        destroyed = true;
        if (pendingSearchRunnable != null) searchDebounceHandler.removeCallbacks(pendingSearchRunnable);
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload(boolean reset) {
        if (reset) {
            loading = subscribers.isEmpty();
            loadingMore = false;
            nextCursor = null;
            hasMore = false;
        } else {
            if (loadingMore || !hasMore || TextUtils.isEmpty(nextCursor)) return;
            loadingMore = true;
        }
        errorText = "";
        updateList();

        final String reqCursor = reset ? null : nextCursor;
        final String reqStatus = statusFilter;
        final String reqSort = sortMode;
        final String reqQuery = searchQuery;

        EveAdminRepository.ResultCallback<EveAdminRevenueModels.PaginatedSubscribersResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminRevenueModels.PaginatedSubscribersResult>() {
                    @Override
                    public void onSuccess(EveAdminRevenueModels.PaginatedSubscribersResult page) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        errorText = "";
                        autoSync.markSynced();
                        if (reset) subscribers.clear();
                        if (page != null) {
                            subscribers.addAll(page.items);
                            nextCursor = page.nextCursor;
                            hasMore = page.hasMore;
                        }
                        updateSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        autoSync.markSynced();
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load subscribers.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPremiumUsersFragment", "reload", errorText, httpStatus);
                        if (!subscribers.isEmpty()) {
                            BulletinFactory.of(EveAdminPremiumUsersFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.revenue.fetchSubscribersPage(token, PAGE_SIZE, reqStatus, reqSort, reqQuery, reqCursor)));
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        String suffix = hasMore ? "+" : "";
        simpleActionBar.setSubtitle(subscribers.size() + suffix + " • " + statusFilter.toLowerCase(Locale.US));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_GRANT_ACTION,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_gift_premium,
                "Grant Premium Access",
                "Lookup by phone, EV-ID, @username, or email (Global or Exam)",
                "Grant"
        ));
        items.add(UItem.asShadow("Filter: " + statusFilter + " • Sort: " + sortMode));

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry, "Retry Loading Subscribers", errorText, "Retry"));
        }
        if (loading && subscribers.isEmpty()) {
            for (int i = 0; i < 6; i++) items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }
        if (subscribers.isEmpty()) {
            items.add(UItem.asShadow("No matching subscribers found."));
            return;
        }

        items.add(UItem.asHeader("Subscribers (" + subscribers.size() + (hasMore ? "+" : "") + ")"));
        for (int i = 0; i < subscribers.size(); i++) {
            EveAdminRevenueModels.EnrichedSubscriberItem sub = subscribers.get(i);
            EveAdminModels.PremiumUserItem u = sub.base;
            String title = !TextUtils.isEmpty(u.displayName) ? u.displayName : sub.bestIdentityLabel();
            String expLabel = u.isLifetime
                    ? "Lifetime"
                    : (u.expiresAt > 0L ? EveAdminUiChrome.formatDateTime(u.expiresAt) : u.status);
            String line2 = sub.bestIdentityLabel() + " • " + sub.grantBadgesSummary() + " • " + expLabel;
            IconBackgroundColors iconColor = "REVOKED".equalsIgnoreCase(u.status)
                    ? IconBackgroundColors.RED
                    : (u.active ? IconBackgroundColors.GREEN : IconBackgroundColors.GRAY);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_USER_ID + i,
                    iconColor.top, iconColor.bottom,
                    R.drawable.settings_account,
                    title,
                    line2,
                    u.active ? "ACTIVE" : u.status
            ));
        }
        if (hasMore) {
            items.add(UItem.asButton(ID_LOAD_MORE, R.drawable.msg_retry, loadingMore ? "Loading more..." : "Load More Subscribers").accent());
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload(true);
        } else if (item.id == ID_GRANT_ACTION) {
            showGrantDialog(null);
        } else if (item.id == ID_LOAD_MORE) {
            reload(false);
        } else {
            int idx = item.id - BASE_USER_ID;
            if (idx >= 0 && idx < subscribers.size()) {
                showSubscriberActions(subscribers.get(idx));
            }
        }
    }

    private void showSubscriberActions(EveAdminRevenueModels.EnrichedSubscriberItem sub) {
        Activity act = getParentActivity();
        if (act == null) return;
        CharSequence[] opts = new CharSequence[]{
                "Open Student 360",
                "Extend +30 Days",
                "Extend Custom Days",
                "Grant Additional Plan",
                "Revoke Access"
        };
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(sub.base.displayName + " (" + sub.bestIdentityLabel() + ")")
                .setItems(opts, (d, which) -> {
                    if (which == 0) {
                        EveAdminModels.AdminStudentItem student = new EveAdminModels.AdminStudentItem(
                                sub.base.userId,
                                sub.eveId,
                                sub.base.email,
                                sub.base.displayName,
                                "",
                                0L,
                                false,
                                sub.username,
                                sub.maskedPhone,
                                "",
                                sub.photoUrl,
                                "",
                                0L
                        );
                        EveAdminUiChrome.safePresentFragment(this, new EveAdminStudentDetailFragment(student, () -> reload(true)));
                    } else if (which == 1) {
                        extendUser(sub.base.userId, 30, "Admin +30d extension");
                    } else if (which == 2) {
                        showCustomExtendDialog(sub);
                    } else if (which == 3) {
                        showGrantDialog(sub);
                    } else if (which == 4) {
                        showRevokeDialog(sub);
                    }
                })
                .show();
    }

    private void showFilterPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] labels = new CharSequence[]{"All", "Active", "Expiring <= 7d", "Expired", "Revoked"};
        final String[] vals = new String[]{FILTER_ALL, FILTER_ACTIVE, FILTER_EXPIRING, FILTER_EXPIRED, FILTER_REVOKED};
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Filter Subscribers")
                .setItems(labels, (d, which) -> {
                    statusFilter = vals[which];
                    reload(true);
                })
                .show();
    }

    private void showSortPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] labels = new CharSequence[]{"Expiry Date", "Newest Updated", "Name (A-Z)"};
        final String[] vals = new String[]{SORT_EXPIRY, SORT_NEWEST, SORT_NAME};
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Sort Subscribers")
                .setItems(labels, (d, which) -> {
                    sortMode = vals[which];
                    reload(true);
                })
                .show();
    }

    private void showCustomExtendDialog(EveAdminRevenueModels.EnrichedSubscriberItem sub) {
        Activity act = getParentActivity();
        if (act == null) return;
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
        EditText daysEt = EveAdminDialogUi.addField(act, form, "Additional Days (1..3650)", "30", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText reasonEt = EveAdminDialogUi.addField(act, form, "Reason (optional)", "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Extend " + sub.base.displayName)
                .setView(form)
                .setPositiveButton("Extend", (d, w) -> {
                    int days = EveAdminDialogUi.parseIntBounded(daysEt, 0, 0, 3650);
                    if (days < 1) {
                        BulletinFactory.of(this).createErrorBulletin("Enter 1 to 3650 days.").show();
                        return;
                    }
                    extendUser(sub.base.userId, days, EveAdminDialogUi.text(reasonEt));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void extendUser(String userId, int days, String reason) {
        String requestId = UUID.randomUUID().toString();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Extended by +" + days + " days").show();
                reload(true);
            }
            @Override public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                        .createErrorBulletin(message != null ? message : "Extend failed").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.revenue.extendPremium(token, userId, days, requestId, reason, false, "", "");
            repo.postSuccess(cb, null);
        });
    }

    private void showRevokeDialog(EveAdminRevenueModels.EnrichedSubscriberItem sub) {
        Activity act = getParentActivity();
        if (act == null) return;
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
        EditText reasonEt = EveAdminDialogUi.addField(act, form, "Mandatory Reason", "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        TextCheckCell notifyCheck = new TextCheckCell(act, getResourceProvider());
        notifyCheck.setTextAndCheck("Send Notification to Student", false, false);
        notifyCheck.setOnClickListener(v -> notifyCheck.setChecked(!notifyCheck.isChecked()));
        form.addView(notifyCheck);

        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Revoke Premium?")
                .setMessage("Revoke access for " + sub.base.displayName + "?")
                .setView(form)
                .setPositiveButton("Revoke", (d, w) -> {
                    String reason = EveAdminDialogUi.text(reasonEt);
                    if (reason.isEmpty()) {
                        BulletinFactory.of(this).createErrorBulletin("A reason is required to revoke access.").show();
                        return;
                    }
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override public void onSuccess(Void data) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Premium access revoked").show();
                            reload(true);
                        }
                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                                    .createErrorBulletin(message != null ? message : "Revoke failed").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.revenue.revokePremium(token, sub.base.userId, reason, notifyCheck.isChecked(),
                                "Premium Access Updated", "Your Premium access was revoked: " + reason);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void showGrantDialog(@Nullable EveAdminRevenueModels.EnrichedSubscriberItem prefill) {
        Activity act = getParentActivity();
        if (act == null) return;
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);

        String prefillId = prefill != null
                ? (!TextUtils.isEmpty(prefill.eveId) ? prefill.eveId : (!TextUtils.isEmpty(prefill.base.userId) ? prefill.base.userId : prefill.base.email))
                : "";
        EditText idEt = EveAdminDialogUi.addField(act, form, "Phone / EV-ID / @username / Email / UID", prefillId, InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText planIdEt = EveAdminDialogUi.addField(act, form, "Plan ID (optional, e.g. default)", "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText planNameEt = EveAdminDialogUi.addField(act, form, "Plan Name", "Admin Premium Access", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText scopeEt = EveAdminDialogUi.addField(act, form, "Scope (GLOBAL or EXAM)", "GLOBAL", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, getResourceProvider());
        EditText examIdEt = EveAdminDialogUi.addField(act, form, "Exam ID (if EXAM scope)", "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText daysEt = EveAdminDialogUi.addField(act, form, "Duration Days (ignored if Lifetime)", "30", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText reasonEt = EveAdminDialogUi.addField(act, form, "Reason / Note", "", InputType.TYPE_CLASS_TEXT, getResourceProvider());

        TextCheckCell lifeCheck = new TextCheckCell(act, getResourceProvider());
        lifeCheck.setTextAndCheck("Lifetime Access (requires confirmation)", false, false);
        lifeCheck.setOnClickListener(v -> lifeCheck.setChecked(!lifeCheck.isChecked()));
        form.addView(lifeCheck);

        TextCheckCell notifyCheck = new TextCheckCell(act, getResourceProvider());
        notifyCheck.setTextAndCheck("Notify Student (in-app + push)", true, false);
        notifyCheck.setOnClickListener(v -> notifyCheck.setChecked(!notifyCheck.isChecked()));
        form.addView(notifyCheck);

        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Grant Premium Access")
                .setView(EveAdminDialogUi.wrapScroll(act, form))
                .setPositiveButton("Grant", (d, w) -> {
                    String identifier = EveAdminDialogUi.text(idEt);
                    String scope = "EXAM".equalsIgnoreCase(EveAdminDialogUi.text(scopeEt)) ? "EXAM" : "GLOBAL";
                    String examId = "EXAM".equals(scope) ? EveAdminDialogUi.text(examIdEt) : "";
                    boolean isLife = lifeCheck.isChecked();
                    int days = isLife ? 0 : EveAdminDialogUi.parseIntBounded(daysEt, 30, 1, 3650);
                    if (identifier.isEmpty()) {
                        BulletinFactory.of(this).createErrorBulletin("Student identifier is required.").show();
                        return;
                    }
                    if ("EXAM".equals(scope) && examId.isEmpty()) {
                        BulletinFactory.of(this).createErrorBulletin("Exam ID is required for EXAM scope.").show();
                        return;
                    }
                    String planId = EveAdminDialogUi.text(planIdEt);
                    String planName = EveAdminDialogUi.textOr(planNameEt, "Admin Premium Access");
                    String reason = EveAdminDialogUi.text(reasonEt);
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override public void onSuccess(Void data) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Premium granted").show();
                            reload(true);
                        }
                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                                    .createErrorBulletin(message != null ? message : "Grant failed").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.revenue.grantPremiumScoped(token, identifier, planId, planName, scope, examId,
                                days, isLife, reason, notifyCheck.isChecked(),
                                "Premium Unlocked", "Your " + planName + " access is now active.");
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }
}
