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

        HubSummary(int activeSubs, int totalSubs, int pendingOrd, int totalOrd, @Nullable EveAdminModels.RevenueAnalyticsData revenue) {
            this.activeSubs = activeSubs;
            this.totalSubs = totalSubs;
            this.pendingOrd = pendingOrd;
            this.totalOrd = totalOrd;
            this.revenue = revenue;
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
                if (chrome != null) {
                    chrome.hideEmptyState();
                }
                if (listView != null && listView.adapter != null) {
                    listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loadingCounts = false;
                countsError = !android.text.TextUtils.isEmpty(message) ? message : "Unable to load live revenue stats.";
                EveErrorReporter.reportAsyncFailure("EveAdminPremiumHubFragment", "loadLiveCounts", countsError, httpStatus);
                if (listView != null && listView.adapter != null) {
                    listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            int active = 0;
            int totalSubs = 0;
            int pending = 0;
            int totalOrd = 0;
            EveAdminModels.RevenueAnalyticsData rev = null;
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
                List<EveAdminModels.PaymentTransactionItem> orders = repo.fetchTransactions(token, 200, "");
                totalOrd = orders != null ? orders.size() : 0;
                if (orders != null) {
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
            repo.postSuccess(cb, new HubSummary(active, totalSubs, pending, totalOrd, rev));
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
        String ordersBadge = pendingOrdersCount >= 0
                ? (pendingOrdersCount > 0 ? pendingOrdersCount + " pending" : totalOrdersCount + " total")
                : null;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PAYMENT_ORDERS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_payment_card,
                "Payment Orders",
                "Order history, failure reasons & CSV export",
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
                "Remove sandbox and incomplete test payment orders",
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
        } else if (item.id == ID_PAYMENT_ORDERS) {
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

    private void confirmClearTestOrders() {
        Activity act = getParentActivity();
        if (act == null || busyCleanup) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Clear Test Orders?")
                .setMessage("Delete sandbox and incomplete (Created, Pending, Expired, Failed) test payment orders? Verified paid UPI orders will be preserved. This action is logged to the audit log.")
                .setPositiveButton("Clear Orders", (d, w) -> {
                    busyCleanup = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override public void onSuccess(Integer deleted) {
                            if (destroyed) return;
                            busyCleanup = false;
                            int count = deleted != null ? deleted : 0;
                            loadLiveCounts();
                            updateList();
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Cleared " + count + " test order(s)").show();
                        }

                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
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
