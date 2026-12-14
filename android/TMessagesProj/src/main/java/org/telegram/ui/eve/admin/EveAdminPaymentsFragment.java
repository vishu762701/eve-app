package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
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
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Edge-to-Edge Payment Orders screen with Telegram filter icon, status color coding,
 * non-wrapping right-aligned amount rows, CSV export + totals, and Telegram Order Detail screen.
 */
public class EveAdminPaymentsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER = 2;
    private static final int MENU_EXPORT_CSV = 3;

    private static final int ID_RETRY = 101;
    private static final int ID_TOTALS = 102;
    private static final int BASE_TX_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String statusFilter = "ALL";
    private String searchQuery = "";
    private List<EveAdminModels.PaymentTransactionItem> transactions = Collections.emptyList();
    private final List<EveAdminModels.PaymentTransactionItem> filteredTransactions = new ArrayList<>();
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

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Payment Orders",
                "Loading...",
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_FILTER) {
                            showStatusFilterPicker();
                        } else if (id == MENU_EXPORT_CSV) {
                            exportOrdersCsv();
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
                            applyLocalSearch("");
                        }

                        @Override
                        public void onSearchCollapse() {
                            applyLocalSearch("");
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString() : "";
                            applyLocalSearch(next);
                        }
                    });
            searchItem.setSearchFieldHint("Search order ID or student email");
            menu.addItem(MENU_FILTER, R.drawable.menu_tag_filter, getResourceProvider());
            menu.addItem(MENU_EXPORT_CSV, R.drawable.msg_share, getResourceProvider());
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
        loading = transactions.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        final String serverFilter = "ALL".equals(statusFilter) ? "" : statusFilter;
        EveAdminRepository.ResultCallback<List<EveAdminModels.PaymentTransactionItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.PaymentTransactionItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.PaymentTransactionItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        transactions = data != null ? data : Collections.emptyList();
                        applyLocalSearch(searchQuery);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load payment orders.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPaymentsFragment", "loadTransactions", errorText, httpStatus);
                        if (!transactions.isEmpty()) {
                            BulletinFactory.of(EveAdminPaymentsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchTransactions(token, 200, serverFilter)));
    }

    private void applyLocalSearch(String query) {
        searchQuery = query != null ? query.trim() : "";
        filteredTransactions.clear();
        String q = searchQuery.toLowerCase(Locale.US);
        for (EveAdminModels.PaymentTransactionItem tx : transactions) {
            if (q.isEmpty()
                    || tx.orderId.toLowerCase(Locale.US).contains(q)
                    || tx.userEmail.toLowerCase(Locale.US).contains(q)
                    || tx.planName.toLowerCase(Locale.US).contains(q)
                    || tx.status.toLowerCase(Locale.US).contains(q)
                    || tx.failureReason.toLowerCase(Locale.US).contains(q)) {
                filteredTransactions.add(tx);
            }
        }
        updateSubtitle();
        updateList();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && transactions.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else if ("ALL".equals(statusFilter)) {
            simpleActionBar.setSubtitle(filteredTransactions.size() + " orders");
        } else {
            simpleActionBar.setSubtitle(filteredTransactions.size() + " " + statusFilter.toLowerCase(Locale.US) + " orders");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && transactions.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Payment Orders", errorText, this::reload);
            } else if (!loading && filteredTransactions.isEmpty()) {
                chrome.showEmptyState(
                        "No Payment Orders",
                        !searchQuery.trim().isEmpty()
                                ? ("No orders matched \"" + searchQuery.trim() + "\".")
                                : "No payment orders found in this filter.",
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

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Orders",
                    errorText,
                    "Retry"));
        }

        if (loading && transactions.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredTransactions.isEmpty()) {
            return;
        }

        long paidRevenueInr = 0L;
        int successCount = 0;
        int pendingCount = 0;
        int failedCount = 0;
        int refundedCount = 0;
        for (EveAdminModels.PaymentTransactionItem tx : filteredTransactions) {
            String st = tx.status.toUpperCase(Locale.US);
            if (isSuccessStatus(st)) {
                successCount++;
                paidRevenueInr += tx.amount;
            } else if (isRefundedStatus(st)) {
                refundedCount++;
            } else if (isFailedStatus(st)) {
                failedCount++;
            } else {
                pendingCount++;
            }
        }

        items.add(UItem.asHeader("Order Summary"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOTALS,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_payment_card,
                "Paid Total: ₹" + paidRevenueInr,
                successCount + " success • " + pendingCount + " pending • " + failedCount + " failed • " + refundedCount + " refunded",
                filteredTransactions.size() + " orders"));
        items.add(UItem.asShadow("Orders reflect checkout state and gateway webhooks. Export CSV from the share icon above."));

        items.add(UItem.asHeader("Orders"));
        for (int i = 0; i < filteredTransactions.size(); i++) {
            EveAdminModels.PaymentTransactionItem tx = filteredTransactions.get(i);
            String st = tx.status != null ? tx.status.toUpperCase(Locale.US) : "PENDING";
            IconBackgroundColors iconColor = isSuccessStatus(st)
                    ? IconBackgroundColors.GREEN
                    : (isRefundedStatus(st)
                            ? IconBackgroundColors.GRAY
                            : (isFailedStatus(st) ? IconBackgroundColors.RED : IconBackgroundColors.ORANGE));
            String topEmail = !TextUtils.isEmpty(tx.userEmail) ? tx.userEmail : tx.orderId;
            String curPrefix = "INR".equalsIgnoreCase(tx.currency) ? "₹" : (tx.currency + " ");
            StringBuilder sub = new StringBuilder();
            sub.append(!TextUtils.isEmpty(tx.planName) ? tx.planName : "Eve Premium")
                    .append(" • ").append(tx.paymentMethod)
                    .append(" • ").append(EveAdminUiChrome.formatDateTime(tx.createdAt));
            if (!TextUtils.isEmpty(tx.failureReason)) {
                sub.append("\n").append(tx.failureReason);
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_TX_ID + i,
                    iconColor.top, iconColor.bottom,
                    R.drawable.msg_payment_card,
                    topEmail,
                    sub.toString(),
                    curPrefix + tx.amount + " • " + st));
        }
    }

    private static boolean isSuccessStatus(String st) {
        return st.contains("PAID") || st.contains("SUCCESS") || st.contains("CAPTUR");
    }

    private static boolean isRefundedStatus(String st) {
        return st.contains("REFUND");
    }

    private static boolean isFailedStatus(String st) {
        return st.contains("FAIL") || st.contains("CANCEL");
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        int idx = item.id - BASE_TX_ID;
        if (idx >= 0 && idx < filteredTransactions.size()) {
            EveAdminUiChrome.safePresentFragment(this, new OrderDetailFragment(filteredTransactions.get(idx)));
        }
    }

    private void showStatusFilterPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final CharSequence[] labels = new CharSequence[]{"All Orders", "Success", "Pending", "Failed", "Refunded"};
        final String[] values = new String[]{"ALL", "SUCCESS", "PENDING", "FAILED", "REFUNDED"};
        int[] icons = new int[]{
                R.drawable.msg_list,
                R.drawable.msg_select,
                R.drawable.msg_recent,
                R.drawable.msg_warning,
                R.drawable.msg_retry
        };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter Payment Orders",
                labels,
                icons,
                which -> {
                    statusFilter = values[which];
                    reload();
                });
    }

    private void exportOrdersCsv() {
        if (filteredTransactions.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("No orders available to export.").show();
            return;
        }
        StringBuilder csv = new StringBuilder();
        csv.append("orderId,userEmail,planName,amount,currency,paymentMethod,providerOrderId,providerPaymentId,status,failureReason,createdAt,expiresAt,paidAt\n");
        for (EveAdminModels.PaymentTransactionItem tx : filteredTransactions) {
            csv.append(csvCell(tx.orderId)).append(',')
                    .append(csvCell(tx.userEmail)).append(',')
                    .append(csvCell(tx.planName)).append(',')
                    .append(tx.amount).append(',')
                    .append(csvCell(tx.currency)).append(',')
                    .append(csvCell(tx.paymentMethod)).append(',')
                    .append(csvCell(tx.providerOrderId)).append(',')
                    .append(csvCell(tx.providerPaymentId)).append(',')
                    .append(csvCell(tx.status)).append(',')
                    .append(csvCell(tx.failureReason)).append(',')
                    .append(tx.createdAt).append(',')
                    .append(tx.expiresAt).append(',')
                    .append(tx.paidAt).append('\n');
        }
        String content = csv.toString();
        Activity act = getParentActivity();
        if (act != null) {
            try {
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("text/csv");
                share.putExtra(Intent.EXTRA_SUBJECT, "EVE Payment Orders (" + filteredTransactions.size() + ")");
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
     * Telegram-style Order Detail screen showing full persisted order snapshot without fake actions.
     */
    public static final class OrderDetailFragment extends BaseFragment {
        private static final int ID_COPY_ORDER_ID = 101;
        private final EveAdminModels.PaymentTransactionItem tx;
        private UniversalRecyclerView listView;

        public OrderDetailFragment(EveAdminModels.PaymentTransactionItem tx) {
            this.tx = tx;
        }

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && tx != null && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            setHasOwnBackground(true);
            EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                    "Order Detail", tx != null ? tx.orderId : "", true, true,
                    this::fillItems,
                    (item, v, pos, x, y) -> {
                        if (item != null && tx != null && item.id == ID_COPY_ORDER_ID && AndroidUtilities.addToClipboard(tx.orderId)) {
                            BulletinFactory.of(this).createCopyBulletin("Order ID copied").show();
                        }
                    },
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) {
                            if (id == -1) finishFragment();
                        }
                    }, null);
            listView = chrome.listView;
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            String curPrefix = "INR".equalsIgnoreCase(tx.currency) ? "₹" : (tx.currency + " ");
            String validity = tx.isLifetime ? "Lifetime" : (tx.durationDays > 0 ? tx.durationDays + " days" : "Standard");
            String planSnapshot = (!TextUtils.isEmpty(tx.planName) ? tx.planName : "Eve Premium") + " (" + validity + ")";

            items.add(UItem.asHeader("Order Snapshot"));
            items.add(SettingsActivity.SettingCell.Factory.of(1, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_log, "Order ID", tx.orderId, null));
            items.add(SettingsActivity.SettingCell.Factory.of(2, IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.settings_account, "Student", !TextUtils.isEmpty(tx.userEmail) ? tx.userEmail : "-", null));
            items.add(SettingsActivity.SettingCell.Factory.of(3, IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.settings_premium, "Plan Snapshot", planSnapshot, curPrefix + tx.amount));
            items.add(SettingsActivity.SettingCell.Factory.of(4, IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_payment_card, "Method & Status", tx.paymentMethod, tx.status.toUpperCase(Locale.US)));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Gateway & Timestamps"));
            items.add(SettingsActivity.SettingCell.Factory.of(5, IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_info, "Provider Payment ID",
                    !TextUtils.isEmpty(tx.providerPaymentId) ? tx.providerPaymentId : (!TextUtils.isEmpty(tx.providerOrderId) ? tx.providerOrderId : "Not yet assigned"), null));
            items.add(SettingsActivity.SettingCell.Factory.of(6, IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_calendar2, "Created", EveAdminUiChrome.formatDateTime(tx.createdAt), null));
            items.add(SettingsActivity.SettingCell.Factory.of(7, IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                    R.drawable.msg_recent, "Expires", tx.expiresAt > 0L ? EveAdminUiChrome.formatDateTime(tx.expiresAt) : "-", null));
            items.add(SettingsActivity.SettingCell.Factory.of(8, IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.ic_ab_done, "Paid At", tx.paidAt > 0L ? EveAdminUiChrome.formatDateTime(tx.paidAt) : "Not paid", null));
            if (!TextUtils.isEmpty(tx.failureReason)) {
                items.add(SettingsActivity.SettingCell.Factory.of(9, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_warning, "Reason / Note", tx.failureReason, null));
            }
            items.add(UItem.asShadow(null));

            items.add(UItem.asButton(ID_COPY_ORDER_ID, R.drawable.msg_copy, "Copy Order ID").accent());
            items.add(UItem.asShadow("Payments update only via verified server webhooks."));
        }
    }
}
