/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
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
 * Unified Telegram-native Manage Premium hub grouping Plan & UPI Settings +
 * Student Checkout Preview, Premium Subscribers, Payment Orders, and Demo Cleanup.
 */
public class EveAdminPremiumHubFragment extends BaseFragment {

    private static final int ID_PLAN_UPI_QR = 101;
    private static final int ID_SUBSCRIBERS = 102;
    private static final int ID_PAYMENT_ORDERS = 103;
    private static final int ID_REV_SUMMARY = 104;
    private static final int ID_REV_14D = 105;
    private static final int ID_RETRY_COUNTS = 106;
    private static final int ID_RECONCILIATION = 107;
    private static final int ID_RESET_DEMO_PLAN = 201;
    private static final int ID_CLEAR_TEST_ORDERS = 202;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loadingCounts = true;
    private String countsError = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadLiveCounts);
    private boolean busyCleanup = false;
    private int activeSubscribersCount = -1;
    private int totalSubscribersCount = -1;
    private int pendingOrdersCount = -1;
    private int totalOrdersCount = -1;
    @Nullable private EveAdminModels.RevenueAnalyticsData revenueData;
    @Nullable private EveAdminModels.TransactionReconciliation reconciliationData;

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
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        EveAdminUiChrome.Chrome setupChrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Manage Premium",
                "Plans, subscribers & orders",
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                null
        );
        chrome = setupChrome;
        listView = setupChrome.listView;
        fragmentView = setupChrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return setupChrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!initialRefreshGate.isWaitingForInitialTransition()) {
            loadLiveCounts();
        }
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private static final class HubSummary {
        final int activeSubs;
        final int totalSubs;
        final int pendingOrd;
        final int totalOrd;
        @Nullable final EveAdminModels.RevenueAnalyticsData revenue;
        @Nullable final EveAdminModels.TransactionReconciliation reconciliation;

        HubSummary(
                int activeSubs,
                int totalSubs,
                int pendingOrd,
                int totalOrd,
                @Nullable EveAdminModels.RevenueAnalyticsData revenue,
                @Nullable EveAdminModels.TransactionReconciliation reconciliation) {
            this.activeSubs = activeSubs;
            this.totalSubs = totalSubs;
            this.pendingOrd = pendingOrd;
            this.totalOrd = totalOrd;
            this.revenue = revenue;
            this.reconciliation = reconciliation;
        }
    }

    private void loadLiveCounts() {
        loadingCounts = revenueData == null && activeSubscribersCount < 0;
        countsError = "";
        if (loadingCounts && listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        EveAdminRepository.ResultCallback<HubSummary> cb = new EveAdminRepository.ResultCallback<HubSummary>() {
            @Override
            public void onSuccess(HubSummary counts) {
                if (destroyed || counts == null) return;
                loadingCounts = false;
                countsError = "";
                activeSubscribersCount = counts.activeSubs;
                totalSubscribersCount = counts.totalSubs;
                pendingOrdersCount = counts.pendingOrd;
                totalOrdersCount = counts.totalOrd;
                if (counts.revenue != null) {
                    revenueData = counts.revenue;
                }
                if (counts.reconciliation != null) {
                    reconciliationData = counts.reconciliation;
                }
                if (chrome != null) {
                    chrome.hideEmptyState();
                }
                updateList();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loadingCounts = false;
                countsError = !android.text.TextUtils.isEmpty(message) ? message : "Unable to load live revenue stats.";
                EveErrorReporter.reportAsyncFailure("EveAdminPremiumHubFragment", "loadLiveCounts", countsError, httpStatus);
                updateList();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            int active = 0;
            int totalSubs = 0;
            int pending = 0;
            int totalOrd = 0;
            EveAdminModels.RevenueAnalyticsData rev = null;
            EveAdminModels.TransactionReconciliation rec = null;
            try {
                List<EveAdminModels.PremiumUserItem> subs = repo.fetchPremiumUsers(token);
                totalSubs = subs != null ? subs.size() : 0;
                if (subs != null) {
                    for (EveAdminModels.PremiumUserItem u : subs) {
                        if (u.active) active++;
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                EveAdminModels.TransactionsResult txResult = repo.fetchTransactionsWithReconciliation(token, 200, "");
                List<EveAdminModels.PaymentTransactionItem> orders = txResult != null ? txResult.transactions : null;
                rec = txResult != null ? txResult.reconciliation : null;
                totalOrd = orders != null ? orders.size() : 0;
                if (rec != null && rec.pending > 0) {
                    pending = rec.pending;
                } else if (orders != null) {
                    for (EveAdminModels.PaymentTransactionItem o : orders) {
                        String st = o.status != null ? o.status.toUpperCase(Locale.US) : "";
                        if ("PENDING".equals(st) || "CREATED".equals(st)) {
                            pending++;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                rev = repo.fetchRevenueAnalytics(token);
            } catch (Throwable ignored) {
            }
            repo.postSuccess(cb, new HubSummary(active, totalSubs, pending, totalOrd, rev, rec));
        });
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Membership & Checkout"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PLAN_UPI_QR,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.settings_premium,
                "Plan, UPI & Checkout Preview",
                "Price, duration, perks & UPI QR settings",
                null
        ));
        items.add(UItem.asShadow("Updates apply immediately to the student upgrade flow. Payments are confirmed only by verified payment webhooks."));

        items.add(UItem.asHeader("Subscribers & Orders"));
        String subsBadge = activeSubscribersCount >= 0
                ? (activeSubscribersCount + " active")
                : (totalSubscribersCount >= 0 ? String.valueOf(totalSubscribersCount) : null);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SUBSCRIBERS,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_groups,
                "Premium Subscribers",
                "Grant, extend, inspect expiry or revoke access",
                subsBadge
        ));
        String ordersBadge;
        if (reconciliationData != null && reconciliationData.stalePending > 0) {
            ordersBadge = reconciliationData.stalePending + " stale";
        } else if (pendingOrdersCount >= 0) {
            ordersBadge = pendingOrdersCount > 0 ? pendingOrdersCount + " pending" : totalOrdersCount + " total";
        } else {
            ordersBadge = null;
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PAYMENT_ORDERS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_payment_card,
                "Payment Orders",
                reconciliationData != null && reconciliationData.stalePending > 0
                        ? String.format(Locale.US, "%d pending (%d stale) • Order history & CSV export",
                                reconciliationData.pending, reconciliationData.stalePending)
                        : "Order history, failure reasons & CSV export",
                ordersBadge
        ));
        items.add(UItem.asShadow("Payments from UPI/QR are processed asynchronously via payment provider webhooks."));

        if (loadingCounts && revenueData == null) {
            items.add(UItem.asHeader("Revenue & Refund Summary"));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asShadow(null));
        } else if (!countsError.isEmpty() && revenueData == null) {
            items.add(UItem.asHeader("Revenue & Refund Summary"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY_COUNTS,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Revenue Stats",
                    countsError,
                    "Retry"
            ));
            items.add(UItem.asShadow(null));
        } else if (revenueData != null) {
            items.add(UItem.asHeader("Revenue & Refund Summary"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REV_SUMMARY,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_stats,
                    String.format(Locale.US, "Gross Revenue: \u20B9%d", revenueData.grossRevenueInr),
                    String.format(Locale.US, "%d paid • %d pending • %d failed • %d refunded",
                            revenueData.paidOrdersCount, revenueData.pendingOrdersCount,
                            revenueData.failedOrdersCount, revenueData.refundedOrdersCount),
                    revenueData.paidOrdersCount + " paid"
            ));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REV_14D,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_calendar2,
                    String.format(Locale.US, "14-Day Revenue: \u20B9%d", revenueData.last14dRevenueInr),
                    String.format(Locale.US, "7d: \u20B9%d • 30d: \u20B9%d • %.1f%% success rate",
                            revenueData.last7dRevenueInr, revenueData.last30dRevenueInr, revenueData.orderSuccessRatePct),
                    "Breakdown"
            ));
            if (reconciliationData != null) {
                boolean hasStale = reconciliationData.stalePending > 0;
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_RECONCILIATION,
                        hasStale ? IconBackgroundColors.ORANGE.top : IconBackgroundColors.GREEN.top,
                        hasStale ? IconBackgroundColors.ORANGE.bottom : IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_info,
                        "Order Reconciliation",
                        buildReconciliationSummary(reconciliationData),
                        hasStale ? (reconciliationData.stalePending + " stale") : "Synced"
                ));
            }
            items.add(UItem.asShadow("Tap 14-Day Revenue above for daily paid order totals."));
        }

        items.add(UItem.asHeader("Clean Demo Data"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_RESET_DEMO_PLAN,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_edit,
                "Reset Demo Plan",
                "Set neutral 'Eve Premium' title, short copy & empty benefits",
                busyCleanup ? "..." : "Reset"
        ));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CLEAR_TEST_ORDERS,
                IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                R.drawable.msg_delete,
                "Clear Test Orders",
                "Preview and remove sandbox/test payment orders",
                busyCleanup ? "..." : "Clear"
        ));
        items.add(UItem.asShadow("Cleanup actions require confirmation and are recorded in the admin audit log."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_PLAN_UPI_QR) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumConfigFragment());
        } else if (item.id == ID_SUBSCRIBERS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumUsersFragment());
        } else if (item.id == ID_PAYMENT_ORDERS || item.id == ID_RECONCILIATION) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPaymentsFragment());
        } else if (item.id == ID_RETRY_COUNTS) {
            loadLiveCounts();
        } else if (item.id == ID_REV_SUMMARY || item.id == ID_REV_14D) {
            showRevenueBreakdownDialog();
        } else if (item.id == ID_RESET_DEMO_PLAN) {
            confirmResetDemoPlan();
        } else if (item.id == ID_CLEAR_TEST_ORDERS) {
            confirmClearTestOrders();
        }
    }

    private void showRevenueBreakdownDialog() {
        Activity act = getParentActivity();
        if (act == null || revenueData == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "Gross: \u20B9%d | 30d: \u20B9%d | 14d: \u20B9%d | 7d: \u20B9%d\n",
                revenueData.grossRevenueInr, revenueData.last30dRevenueInr, revenueData.last14dRevenueInr, revenueData.last7dRevenueInr));
        sb.append(String.format(Locale.US, "Orders: %d paid, %d pending, %d failed, %d refunded\n\n",
                revenueData.paidOrdersCount, revenueData.pendingOrdersCount, revenueData.failedOrdersCount, revenueData.refundedOrdersCount));
        sb.append("Last 14 Days:\n");
        if (revenueData.daily14dBreakdown.isEmpty()) {
            sb.append("No daily entries.");
        } else {
            for (EveAdminModels.DailyRevenuePoint p : revenueData.daily14dBreakdown) {
                sb.append(p.date).append("  \u2022  \u20B9").append(p.revenueInr)
                        .append(" (").append(p.paidCount).append(" paid)\n");
            }
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("14-Day Revenue & Orders")
                .setMessage(sb.toString().trim())
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private void confirmResetDemoPlan() {
        Activity act = getParentActivity();
        if (act == null || busyCleanup) return;
        AlertDialog.Builder resetBuilder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Reset Demo Plan?")
                .setMessage("Reset plan name to 'Eve Premium', set a neutral short description, and clear all listed benefits? Pricing and merchant VPA stay unchanged. This action is logged to the audit log.")
                .setPositiveButton("Reset Plan", (d, w) -> {
                    busyCleanup = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override public void onSuccess(Void data) {
                            if (destroyed) return;
                            busyCleanup = false;
                            updateList();
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Premium plan reset to neutral defaults").show();
                        }

                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            busyCleanup = false;
                            updateList();
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createErrorBulletin(message != null ? message : "Reset failed").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.resetDemoPlan(token);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(resetBuilder.create());
    }

    public static String buildReconciliationSummary(@NonNull EveAdminModels.TransactionReconciliation rec) {
        return String.format(Locale.US, "%d paid \u2022 %d pending (%d stale) \u2022 %d expired \u2022 %d failed \u2022 %d refunded",
                rec.paid, rec.pending, rec.stalePending, rec.expired, rec.failed, rec.refunded);
    }

    public static String buildClearTestOrdersConfirmMessage(int wouldDeleteCount) {
        return "Delete " + Math.max(0, wouldDeleteCount)
                + " sandbox/test orders? Real customer UPI/QR orders will not be affected.";
    }

    private void confirmClearTestOrders() {
        Activity act = getParentActivity();
        if (act == null || busyCleanup || destroyed) return;
        busyCleanup = true;
        updateList();
        EveAdminRepository.ResultCallback<Integer> dryRunCb = new EveAdminRepository.ResultCallback<Integer>() {
            @Override
            public void onSuccess(Integer wouldDelete) {
                if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                busyCleanup = false;
                updateList();
                int count = wouldDelete != null ? Math.max(0, wouldDelete) : 0;
                if (count == 0) {
                    BulletinFactory.of(EveAdminPremiumHubFragment.this)
                            .createSimpleBulletin(R.raw.info, "No sandbox/test orders to clear. Real customer orders are protected.")
                            .show();
                    return;
                }
                showClearTestOrdersConfirmationDialog(count);
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                busyCleanup = false;
                updateList();
                BulletinFactory.of(EveAdminPremiumHubFragment.this)
                        .createErrorBulletin(message != null ? message : "Unable to preview test orders.").show();
            }
        };
        repo.runWithAdminToken(dryRunCb, token -> repo.postSuccess(dryRunCb, repo.clearTestOrdersDryRun(token)));
    }

    private void showClearTestOrdersConfirmationDialog(int wouldDeleteCount) {
        Activity act = getParentActivity();
        if (act == null || busyCleanup || destroyed) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Clear Test Orders?")
                .setMessage(buildClearTestOrdersConfirmMessage(wouldDeleteCount))
                .setPositiveButton("Clear Orders", (d, w) -> {
                    busyCleanup = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override public void onSuccess(Integer deleted) {
                            if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                            busyCleanup = false;
                            int count = deleted != null ? deleted : 0;
                            loadLiveCounts();
                            updateList();
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Cleared " + count + " test order(s)").show();
                        }

                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                            busyCleanup = false;
                            updateList();
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createErrorBulletin(message != null ? message : "Clear failed").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.clearTestOrders(token)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
