package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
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

/**
 * Cursor-paginated Payment Orders directory with masked phone/EV-ID identity,
 * coupon & discount breakdown, Play Product ID, masked CSV export, and
 * OrderDetailFragment with full event timeline & isolated admin refund.
 */
public class EveAdminPaymentsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER = 2;
    private static final int MENU_EXPORT_CSV = 3;

    private static final int PAGE_SIZE = 50;
    private static final int ID_RETRY = 101;
    private static final int ID_TOTALS = 102;
    private static final int ID_LOAD_MORE = 103;
    private static final int BASE_TX_ID = 1000;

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
    private String statusFilter = "ALL";
    private String couponFilter = "";
    private String searchQuery = "";
    @Nullable private EveAdminModels.TransactionReconciliation reconciliation;
    private final List<EveAdminRevenueModels.EnrichedOrderItem> orders = new ArrayList<>();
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
                "Payment Orders", "Loading...", false,
                this::fillItems, this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) finishFragment();
                        else if (id == MENU_FILTER) showFilterPicker();
                        else if (id == MENU_EXPORT_CSV) exportOrdersCsv();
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
            searchItem.setSearchFieldHint("Order ID, phone, EV-ID, coupon, or email");
            menu.addItem(MENU_FILTER, R.drawable.menu_tag_filter, getResourceProvider());
            menu.addItem(MENU_EXPORT_CSV, R.drawable.msg_share, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    private void scheduleSearch(String query) {
        String clean = query != null ? query.trim() : "";
        if (clean.equals(searchQuery)) return;
        searchQuery = clean;
        if (pendingSearchRunnable != null) searchDebounceHandler.removeCallbacks(pendingSearchRunnable);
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
            loading = orders.isEmpty();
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
        EveAdminRepository.ResultCallback<EveAdminRevenueModels.PaginatedTransactionsResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminRevenueModels.PaginatedTransactionsResult>() {
                    @Override
                    public void onSuccess(EveAdminRevenueModels.PaginatedTransactionsResult page) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        errorText = "";
                        autoSync.markSynced();
                        if (reset) orders.clear();
                        if (page != null) {
                            orders.addAll(page.items);
                            reconciliation = page.reconciliation;
                            nextCursor = page.nextCursor;
                            hasMore = page.hasMore;
                        }
                        if (simpleActionBar != null) {
                            simpleActionBar.setSubtitle(orders.size() + (hasMore ? "+" : "") + " orders • " + statusFilter.toLowerCase(Locale.US));
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        loadingMore = false;
                        autoSync.markSynced();
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load payment orders.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPaymentsFragment", "reload", errorText, httpStatus);
                        if (!orders.isEmpty()) {
                            BulletinFactory.of(EveAdminPaymentsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.revenue.fetchTransactionsPage(token, PAGE_SIZE, statusFilter, null, couponFilter, searchQuery, reqCursor)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry, "Retry Loading Orders", errorText, "Retry"));
        }

        if (loading && orders.isEmpty()) {
            for (int i = 0; i < 6; i++) items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }

        if (reconciliation != null) {
            items.add(UItem.asHeader("Reconciliation"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TOTALS,
                    reconciliation.stalePending > 0 ? IconBackgroundColors.ORANGE.top : IconBackgroundColors.GREEN.top,
                    reconciliation.stalePending > 0 ? IconBackgroundColors.ORANGE.bottom : IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_payment_card,
                    reconciliation.paid + " Paid • " + reconciliation.pending + " Pending",
                    reconciliation.stalePending + " stale • " + reconciliation.failed + " failed • " + reconciliation.refunded + " refunded",
                    orders.size() + (hasMore ? "+" : "")
            ));
        }

        if (orders.isEmpty()) {
            items.add(UItem.asShadow("No payment orders found for this filter."));
            return;
        }

        items.add(UItem.asHeader("Orders"));
        for (int i = 0; i < orders.size(); i++) {
            EveAdminRevenueModels.EnrichedOrderItem item = orders.get(i);
            EveAdminModels.PaymentTransactionItem tx = item.base;
            String st = tx.status != null ? tx.status.toUpperCase(Locale.US) : "PENDING";
            IconBackgroundColors iconColor = isSuccessStatus(st)
                    ? IconBackgroundColors.GREEN
                    : (isRefundedStatus(st) ? IconBackgroundColors.GRAY : (isFailedStatus(st) ? IconBackgroundColors.RED : IconBackgroundColors.ORANGE));
            String title = item.studentDisplayTitle();
            StringBuilder sub = new StringBuilder(item.studentIdentitySubtitle());
            sub.append(" • ").append(!TextUtils.isEmpty(tx.planName) ? tx.planName : "Eve Premium");
            if (!item.couponCode.isEmpty()) {
                sub.append(" • ").append(item.couponCode);
                if (item.discountPaise > 0L) sub.append(" (-\u20B9").append(item.discountPaise / 100L).append(")");
            }
            if (!item.googlePlayProductId.isEmpty()) {
                sub.append(" • ").append(item.googlePlayProductId);
            }
            if (item.isTest) {
                sub.append(" • TEST");
            }
            double finalInr = item.amountPaise > 0L ? (item.amountPaise / 100.0) : tx.amount;
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_TX_ID + i,
                    iconColor.top, iconColor.bottom,
                    R.drawable.msg_payment_card,
                    title,
                    sub.toString(),
                    String.format(Locale.US, "\u20B9%.0f • %s", finalInr, st)
            ));
        }
        if (hasMore) {
            items.add(UItem.asButton(ID_LOAD_MORE, R.drawable.msg_retry, loadingMore ? "Loading more..." : "Load More Orders").accent());
        }
        items.add(UItem.asShadow("CSV export masks phone numbers by default. Tap any order for payment timeline and refund controls."));
    }

    private static boolean isSuccessStatus(String st) {
        return st.contains("PAID") || st.contains("SUCCESS") || st.contains("CAPTUR");
    }
    private static boolean isRefundedStatus(String st) { return st.contains("REFUND"); }
    private static boolean isFailedStatus(String st) { return st.contains("FAIL") || st.contains("CANCEL"); }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) reload(true);
        else if (item.id == ID_LOAD_MORE) reload(false);
        else {
            int idx = item.id - BASE_TX_ID;
            if (idx >= 0 && idx < orders.size()) {
                EveAdminUiChrome.safePresentFragment(this, new OrderDetailFragment(orders.get(idx), () -> reload(true)));
            }
        }
    }

    private void showFilterPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] labels = new CharSequence[]{"All Orders", "Success", "Pending", "Failed", "Refunded", "Filter by Coupon Code"};
        final String[] vals = new String[]{"ALL", "SUCCESS", "PENDING", "FAILED", "REFUNDED", "COUPON"};
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Filter Payment Orders")
                .setItems(labels, (d, which) -> {
                    if ("COUPON".equals(vals[which])) {
                        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
                        EditText cEt = EveAdminDialogUi.addField(act, form, "Coupon Code (blank to clear)", couponFilter, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, getResourceProvider());
                        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                                .setTitle("Filter by Coupon")
                                .setView(form)
                                .setPositiveButton("Apply", (dd, ww) -> {
                                    couponFilter = EveAdminDialogUi.text(cEt).toUpperCase(Locale.US);
                                    reload(true);
                                })
                                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                                .create());
                    } else {
                        statusFilter = vals[which];
                        reload(true);
                    }
                })
                .show();
    }

    private void exportOrdersCsv() {
        if (orders.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("No orders available to export.").show();
            return;
        }
        StringBuilder csv = new StringBuilder();
        csv.append("orderId,studentName,maskedPhone,eveId,planName,couponCode,discountPaise,finalAmountPaise,googlePlayProductId,isTest,paymentMethod,status,createdAt,paidAt\n");
        for (EveAdminRevenueModels.EnrichedOrderItem item : orders) {
            EveAdminModels.PaymentTransactionItem tx = item.base;
            csv.append(csvCell(tx.orderId)).append(',')
                    .append(csvCell(item.studentDisplayTitle())).append(',')
                    .append(csvCell(item.maskedPhone)).append(',')
                    .append(csvCell(item.eveId)).append(',')
                    .append(csvCell(tx.planName)).append(',')
                    .append(csvCell(item.couponCode)).append(',')
                    .append(item.discountPaise).append(',')
                    .append(item.amountPaise).append(',')
                    .append(csvCell(item.googlePlayProductId)).append(',')
                    .append(item.isTest).append(',')
                    .append(csvCell(tx.paymentMethod)).append(',')
                    .append(csvCell(tx.status)).append(',')
                    .append(tx.createdAt).append(',')
                    .append(tx.paidAt).append('\n');
        }
        String content = csv.toString();
        Activity act = getParentActivity();
        if (act != null) {
            try {
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("text/csv");
                share.putExtra(Intent.EXTRA_SUBJECT, "EVE Payment Orders (" + orders.size() + ")");
                share.putExtra(Intent.EXTRA_TEXT, content);
                act.startActivity(Intent.createChooser(share, "Export Payment Orders CSV"));
                return;
            } catch (Throwable ignored) {
            }
        }
        if (AndroidUtilities.addToClipboard(content)) {
            BulletinFactory.of(this).createCopyBulletin("Orders CSV copied to clipboard").show();
        }
    }

    private static String csvCell(@Nullable String value) {
        if (value == null) return "\"\"";
        String safe = value.replace("\"", "\"\"");
        if (safe.startsWith("=") || safe.startsWith("+") || safe.startsWith("-") || safe.startsWith("@")) {
            safe = "'" + safe;
        }
        return "\"" + safe + "\"";
    }

    /**
     * Full Order Detail screen loading GET /api/admin/premium/orders/:orderId/events
     * with payment timeline, Open Student 360, Copy Order ID, and Mark Refunded.
     */
    public static final class OrderDetailFragment extends BaseFragment {
        private static final int ID_COPY_ORDER_ID = 101;
        private static final int ID_OPEN_STUDENT = 102;
        private static final int ID_MARK_REFUNDED = 103;
        private static final int BASE_EVENT_ID = 600;

        private final EveAdminRepository repo = EveAdminRepository.getInstance();
        private final EveAdminRevenueModels.EnrichedOrderItem enriched;
        @Nullable private final Runnable onMutated;
        private UniversalRecyclerView listView;
        @Nullable private EveAdminRevenueModels.OrderEventsResult eventsResult;
        private boolean loadingEvents = true;
        private boolean destroyed = false;

        public OrderDetailFragment(EveAdminModels.PaymentTransactionItem tx) {
            this(new EveAdminRevenueModels.EnrichedOrderItem(
                    tx, "", "Student", "", false, "", "", "", "", "",
                    tx.amount * 100L, tx.amount * 100L, 0L, "", "", false
            ), null);
        }

        public OrderDetailFragment(EveAdminRevenueModels.EnrichedOrderItem enriched, @Nullable Runnable onMutated) {
            this.enriched = enriched;
            this.onMutated = onMutated;
        }

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && enriched != null && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            destroyed = false;
            setHasOwnBackground(true);
            EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                    "Order Detail", enriched.base.orderId, true, true,
                    this::fillItems,
                    this::onClick,
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) { if (id == -1) finishFragment(); }
                    },
                    null
            );
            listView = chrome.listView;
            fragmentView = chrome.rootView;
            loadEvents();
            return chrome.rootView;
        }

        @Override public void onFragmentDestroy() {
            destroyed = true;
            super.onFragmentDestroy();
        }

        private void loadEvents() {
            loadingEvents = true;
            EveAdminRepository.ResultCallback<EveAdminRevenueModels.OrderEventsResult> cb =
                    new EveAdminRepository.ResultCallback<EveAdminRevenueModels.OrderEventsResult>() {
                        @Override public void onSuccess(EveAdminRevenueModels.OrderEventsResult data) {
                            if (destroyed) return;
                            loadingEvents = false;
                            eventsResult = data;
                            if (listView != null && listView.adapter != null) listView.adapter.update(true);
                        }
                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            loadingEvents = false;
                            if (listView != null && listView.adapter != null) listView.adapter.update(true);
                        }
                    };
            repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revenue.fetchOrderEvents(token, enriched.base.orderId)));
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            EveAdminModels.PaymentTransactionItem tx = enriched.base;
            double finalInr = enriched.amountPaise > 0L ? (enriched.amountPaise / 100.0) : tx.amount;

            items.add(UItem.asHeader("Order Snapshot"));
            items.add(SettingsActivity.SettingCell.Factory.of(1, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_log, "Order ID", tx.orderId, null));
            items.add(SettingsActivity.SettingCell.Factory.of(2, IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.settings_account, enriched.studentDisplayTitle(), enriched.studentIdentitySubtitle(), null));
            items.add(SettingsActivity.SettingCell.Factory.of(3, IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.settings_premium, !TextUtils.isEmpty(tx.planName) ? tx.planName : "Eve Premium",
                    tx.paymentMethod + (enriched.isTest ? " • TEST ORDER" : ""),
                    String.format(Locale.US, "\u20B9%.0f", finalInr)));
            if (!enriched.couponCode.isEmpty() || enriched.discountPaise > 0L) {
                items.add(SettingsActivity.SettingCell.Factory.of(4, IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                        R.drawable.msg_gift_premium, "Coupon: " + enriched.couponCode,
                        String.format(Locale.US, "Discount: \u20B9%.0f", enriched.discountPaise / 100.0), null));
            }
            if (!enriched.googlePlayProductId.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(5, IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_info, "Google Play SKU", enriched.googlePlayProductId, null));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(6, IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_calendar2, "Status: " + tx.status.toUpperCase(Locale.US),
                    "Created " + EveAdminUiChrome.formatDateTime(tx.createdAt), null));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Payment Timeline"));
            if (loadingEvents && eventsResult == null) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            } else if (eventsResult != null && !eventsResult.events.isEmpty()) {
                for (int i = 0; i < eventsResult.events.size(); i++) {
                    EveAdminRevenueModels.OrderEventItem ev = eventsResult.events.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_EVENT_ID + i,
                            IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                            R.drawable.msg_info,
                            ev.eventType,
                            ev.provider + " • " + ev.statusFrom + " → " + ev.statusTo
                                    + (!ev.payloadSummary.isEmpty() ? "\n" + ev.payloadSummary : ""),
                            EveAdminUiChrome.formatDateTime(ev.createdAt)
                    ));
                }
            } else {
                items.add(UItem.asShadow("No payment events recorded yet."));
            }

            if (eventsResult != null && eventsResult.grant != null) {
                items.add(UItem.asShadow("Linked Grant: " + eventsResult.grant.scopeType
                        + (eventsResult.grant.scopeExamId.isEmpty() ? "" : ":" + eventsResult.grant.scopeExamId)
                        + " • Status: " + eventsResult.grant.effectiveStatus));
            }

            items.add(UItem.asButton(ID_COPY_ORDER_ID, R.drawable.msg_copy, "Copy Order ID").accent());
            if (!TextUtils.isEmpty(enriched.userId)) {
                items.add(UItem.asButton(ID_OPEN_STUDENT, R.drawable.settings_account, "Open Student 360").accent());
            }
            if (!isRefundedStatus(tx.status.toUpperCase(Locale.US))) {
                items.add(UItem.asButton(ID_MARK_REFUNDED, R.drawable.msg_delete, "Mark Refunded & Revoke Grant").red());
            }
        }

        private void onClick(UItem item, View v, int pos, float x, float y) {
            if (item == null) return;
            if (item.id == ID_COPY_ORDER_ID) {
                if (AndroidUtilities.addToClipboard(enriched.base.orderId)) {
                    BulletinFactory.of(this).createCopyBulletin("Order ID copied").show();
                }
            } else if (item.id == ID_OPEN_STUDENT && !TextUtils.isEmpty(enriched.userId)) {
                EveAdminModels.AdminStudentItem student = new EveAdminModels.AdminStudentItem(
                        enriched.userId, enriched.eveId, enriched.base.userEmail,
                        enriched.studentDisplayTitle(), "", 0L, false,
                        enriched.username, enriched.maskedPhone, "", enriched.photoUrl, "", 0L
                );
                EveAdminUiChrome.safePresentFragment(this, new EveAdminStudentDetailFragment(student, onMutated));
            } else if (item.id == ID_MARK_REFUNDED) {
                showRefundDialog();
            }
        }

        private void showRefundDialog() {
            Activity act = getParentActivity();
            if (act == null) return;
            LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
            EditText reasonEt = EveAdminDialogUi.addField(act, form, "Mandatory Refund Reason", "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
            TextCheckCell notifyCheck = new TextCheckCell(act, getResourceProvider());
            notifyCheck.setTextAndCheck("Notify Student", false, false);
            notifyCheck.setOnClickListener(v -> notifyCheck.setChecked(!notifyCheck.isChecked()));
            form.addView(notifyCheck);

            showDialog(new AlertDialog.Builder(act, getResourceProvider())
                    .setTitle("Refund Order?")
                    .setMessage("This marks the order REFUNDED and revokes ONLY the grant linked to this order.")
                    .setView(form)
                    .setPositiveButton("Refund", (d, w) -> {
                        String reason = EveAdminDialogUi.text(reasonEt);
                        if (reason.isEmpty()) {
                            BulletinFactory.of(this).createErrorBulletin("Refund reason is required.").show();
                            return;
                        }
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override public void onSuccess(Void data) {
                                if (destroyed) return;
                                BulletinFactory.of(OrderDetailFragment.this)
                                        .createSimpleBulletin(R.raw.contact_check, "Order refunded & grant revoked").show();
                                if (onMutated != null) onMutated.run();
                                finishFragment();
                            }
                            @Override public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                BulletinFactory.of(OrderDetailFragment.this)
                                        .createErrorBulletin(message != null ? message : "Refund failed").show();
                            }
                        };
                        repo.runWithAdminToken(cb, token -> {
                            repo.revenue.refundOrder(token, enriched.base.orderId, reason, notifyCheck.isChecked());
                            repo.postSuccess(cb, null);
                        });
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .makeRed(AlertDialog.BUTTON_POSITIVE)
                    .create());
        }
    }
}
