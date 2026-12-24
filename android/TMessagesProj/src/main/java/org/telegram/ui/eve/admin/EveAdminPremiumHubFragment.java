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
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.premium.EvePremiumRepository;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Rebuilt Telegram-native Manage Premium hub backed by a single fast
 * GET /api/admin/premium/summary call with inline 14-day IST revenue chart,
 * KPI rows, sales-by-plan breakdown, catalog links, and overflow cleanup actions.
 */
public class EveAdminPremiumHubFragment extends BaseFragment {

    private static final int MENU_MORE = 1;
    private static final int MENU_RESET_DEMO_PLAN = 201;
    private static final int MENU_CLEAR_TEST_ORDERS = 202;

    private static final int ID_CHART_14D = 90;
    private static final int ID_KPI_GROSS_NET = 91;
    private static final int ID_KPI_WINDOWS = 92;
    private static final int ID_KPI_ORDERS = 93;
    private static final int ID_RETRY_SUMMARY = 94;
    private static final int BASE_SALES_PLAN_ID = 500;

    private static final int ID_PLANS_PRICING = 101;
    private static final int ID_GATES = 102;
    private static final int ID_COUPONS = 103;
    private static final int ID_CHECKOUT_SETTINGS = 104;
    private static final int ID_SUBSCRIBERS = 105;
    private static final int ID_PAYMENT_ORDERS = 106;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loading = true;
    private String errorText = "";
    private boolean destroyed = false;
    private boolean busyCleanup = false;
    private final EveAdminUiChrome.AutoSyncController autoSync =
            new EveAdminUiChrome.AutoSyncController(this::loadSummary);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadSummary);
    @Nullable private EveAdminRevenueModels.PremiumSummaryData summaryData;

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
        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Manage Premium",
                "Commercial engine & revenue",
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_RESET_DEMO_PLAN) {
                            confirmResetDemoPlan();
                        } else if (id == MENU_CLEAR_TEST_ORDERS) {
                            confirmClearTestOrders();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.addSubItem(MENU_RESET_DEMO_PLAN, R.drawable.msg_edit, "Reset Demo Plan");
            moreItem.addSubItem(MENU_CLEAR_TEST_ORDERS, R.drawable.msg_delete, "Clear Test Orders");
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
        if (!initialRefreshGate.isWaitingForInitialTransition()) {
            autoSync.onResume();
        }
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

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void loadSummary() {
        loading = summaryData == null;
        errorText = "";
        if (loading) {
            updateList();
        }
        EveAdminRepository.ResultCallback<EveAdminRevenueModels.PremiumSummaryData> cb =
                new EveAdminRepository.ResultCallback<EveAdminRevenueModels.PremiumSummaryData>() {
                    @Override
                    public void onSuccess(EveAdminRevenueModels.PremiumSummaryData data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        summaryData = data;
                        autoSync.markSynced();
                        if (chrome != null) {
                            chrome.hideEmptyState();
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load premium summary.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPremiumHubFragment", "loadSummary", errorText, httpStatus);
                        if (summaryData != null) {
                            BulletinFactory.of(EveAdminPremiumHubFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revenue.fetchPremiumSummary(token)));
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (loading && summaryData == null) {
            items.add(UItem.asHeader("14-Day Revenue (IST)"));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asShadow(null));
        } else if (!errorText.isEmpty() && summaryData == null) {
            items.add(UItem.asHeader("Summary Unavailable"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY_SUMMARY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Summary",
                    errorText,
                    "Retry"
            ));
            items.add(UItem.asShadow(null));
        } else if (summaryData != null) {
            items.add(EveAdminRevenueBarChartView.Factory.of(
                    ID_CHART_14D,
                    summaryData.daily14dBreakdown,
                    summaryData.timezone
            ));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_KPI_GROSS_NET,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.eve_ic_fluent_overview,
                    String.format(Locale.US, "Net: \u20B9%.0f • Gross: \u20B9%.0f",
                            summaryData.netCollectionsInr, summaryData.grossCollectionsInr),
                    String.format(Locale.US, "Refunds: \u20B9%.0f • Discounts: \u20B9%.0f",
                            summaryData.refundTotalInr, summaryData.discountTotalInr),
                    summaryData.paidOrders + " paid"
            ));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_KPI_WINDOWS,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.eve_ic_fluent_calendar,
                    String.format(Locale.US, "7d: \u20B9%.0f • 30d: \u20B9%.0f",
                            summaryData.last7dRevenueInr, summaryData.last30dRevenueInr),
                    String.format(Locale.US, "14d IST total: \u20B9%.0f • Success rate: %.1f%%",
                            summaryData.getLast14dRevenueInr(), summaryData.orderSuccessRatePct),
                    String.format(Locale.US, "%.1f%%", summaryData.orderSuccessRatePct)
            ));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_KPI_ORDERS,
                    summaryData.pendingOrders > 0 ? IconBackgroundColors.ORANGE.top : IconBackgroundColors.GRAY.top,
                    summaryData.pendingOrders > 0 ? IconBackgroundColors.ORANGE.bottom : IconBackgroundColors.GRAY.bottom,
                    R.drawable.eve_ic_fluent_info,
                    String.format(Locale.US, "%d Paid • %d Pending • %d Failed • %d Refunded",
                            summaryData.paidOrders, summaryData.pendingOrders,
                            summaryData.failedOrders, summaryData.refundedOrders),
                    "Live orders only (sandbox/test & admin grants excluded from revenue)",
                    null
            ));
            if (!summaryData.salesByPlan.isEmpty()) {
                items.add(UItem.asShadow(null));
                items.add(UItem.asHeader("Sales by Plan"));
                for (int i = 0; i < Math.min(8, summaryData.salesByPlan.size()); i++) {
                    EveAdminRevenueModels.SalesByPlanItem sp = summaryData.salesByPlan.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SALES_PLAN_ID + i,
                            IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                            R.drawable.settings_premium,
                            sp.planName,
                            String.format(Locale.US, "%d orders • \u20B9%.0f discounts",
                                    sp.ordersCount, sp.discountPaise / 100.0),
                            String.format(Locale.US, "\u20B9%.0f", sp.revenueInr)
                    ));
                }
            }
            items.add(UItem.asShadow("Daily bars are strictly grouped in Asia/Kolkata (IST, UTC+5:30)."));
        }

        items.add(UItem.asHeader("Commercial Engine"));
        String plansBadge = summaryData != null ? (summaryData.activePlansCount + " active") : null;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PLANS_PRICING,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.settings_premium,
                "Plans & Pricing",
                "Global & exam-specific tiers, Play SKUs & archive",
                plansBadge
        ));
        String gatesBadge = summaryData != null
                ? (summaryData.gates.freeAttemptsPerTest + " free")
                : null;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_GATES,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.eve_ic_fluent_lock,
                "Free vs Premium Gates",
                "Attempt limits, topic/PYQ, explanations, rank & cutoff locks",
                gatesBadge
        ));
        String couponsBadge = summaryData != null ? (summaryData.activeCouponsCount + " active") : null;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_COUPONS,
                IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                R.drawable.eve_ic_fluent_tag,
                "Coupons & Offers",
                "Promo codes, caps, expiry & live redemption counts",
                couponsBadge
        ));
        EvePremiumRepository.PremiumSnapshot cachedStudentSnap = EvePremiumRepository.getInstance().getCachedSnapshot();
        String checkoutMode = cachedStudentSnap != null && cachedStudentSnap.plan != null
                ? cachedStudentSnap.plan.checkoutMode
                : "play_billing";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CHECKOUT_SETTINGS,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.filled_profile_settings,
                "Checkout & Play Settings",
                "Mode: " + checkoutMode + " • Merchant VPA is Owner-only",
                "play_billing".equalsIgnoreCase(checkoutMode) ? "Play" : "UPI"
        ));

        items.add(UItem.asShadow(null));
        items.add(UItem.asHeader("Subscribers & Orders"));
        String subsBadge = summaryData != null
                ? (summaryData.activeSubscribers + " active"
                + (summaryData.expiring7d > 0 ? " • " + summaryData.expiring7d + " expiring" : ""))
                : null;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SUBSCRIBERS,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.settings_account,
                "Premium Subscribers",
                "Search by phone/EV-ID, grant scoped plans, extend or revoke",
                subsBadge
        ));
        String ordersBadge = summaryData != null
                ? (summaryData.pendingOrders > 0 ? (summaryData.pendingOrders + " pending") : (summaryData.paidOrders + " paid"))
                : null;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PAYMENT_ORDERS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.eve_ic_fluent_payment,
                "Payment Orders",
                "Cursor-paginated ledger, event timeline, refund & masked CSV",
                ordersBadge
        ));
        items.add(UItem.asShadow("Cleanup tools (Reset Demo Plan, Clear Test Orders) are inside the top-right overflow menu."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY_SUMMARY) {
            loadSummary();
        } else if (item.id == ID_PLANS_PRICING) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumPlansFragment());
        } else if (item.id == ID_GATES) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumGatesFragment());
        } else if (item.id == ID_COUPONS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumCouponsFragment());
        } else if (item.id == ID_CHECKOUT_SETTINGS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumConfigFragment());
        } else if (item.id == ID_SUBSCRIBERS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumUsersFragment());
        } else if (item.id == ID_PAYMENT_ORDERS || item.id == ID_KPI_ORDERS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminPaymentsFragment());
        }
    }

    private void confirmResetDemoPlan() {
        Activity act = getParentActivity();
        if (act == null || busyCleanup) return;
        AlertDialog.Builder resetBuilder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Reset Demo Plan?")
                .setMessage("Reset legacy default plan name to 'Eve Premium', neutral short copy, and empty benefits? Active multi-tier plans and merchant VPA stay unchanged.")
                .setPositiveButton("Reset Plan", (d, w) -> {
                    busyCleanup = true;
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            busyCleanup = false;
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Premium plan reset to neutral defaults").show();
                            loadSummary();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            busyCleanup = false;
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
        EveAdminRepository.ResultCallback<Integer> dryRunCb = new EveAdminRepository.ResultCallback<Integer>() {
            @Override
            public void onSuccess(Integer wouldDelete) {
                if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                busyCleanup = false;
                int count = wouldDelete != null ? Math.max(0, wouldDelete) : 0;
                if (count == 0) {
                    BulletinFactory.of(EveAdminPremiumHubFragment.this)
                            .createSimpleBulletin(R.raw.info, "No sandbox/test orders to clear. Real customer orders are protected.")
                            .show();
                    return;
                }
                showClearTestOrdersTypeConfirmDialog(count);
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                busyCleanup = false;
                BulletinFactory.of(EveAdminPremiumHubFragment.this)
                        .createErrorBulletin(message != null ? message : "Unable to preview test orders.").show();
            }
        };
        repo.runWithAdminToken(dryRunCb, token -> repo.postSuccess(dryRunCb, repo.clearTestOrdersDryRun(token)));
    }

    private void showClearTestOrdersTypeConfirmDialog(int wouldDeleteCount) {
        Activity act = getParentActivity();
        if (act == null || busyCleanup || destroyed) return;

        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
        EditTextBoldCursor confirmInput = new EditTextBoldCursor(act);
        confirmInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        confirmInput.setHint("Type DELETE to confirm");
        confirmInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()));
        confirmInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, getResourceProvider()));
        confirmInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, getResourceProvider()));
        form.addView(confirmInput);

        AlertDialog dialog = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Clear Test Orders?")
                .setMessage(buildClearTestOrdersConfirmMessage(wouldDeleteCount) + "\n\nType DELETE below to confirm (targets is_test=1 / sandbox orders only).")
                .setView(form)
                .setPositiveButton("Clear Orders", (d, w) -> {
                    String typed = confirmInput.getText() != null ? confirmInput.getText().toString().trim() : "";
                    if (!"DELETE".equals(typed)) {
                        BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                .createErrorBulletin("Confirmation word DELETE is required.").show();
                        return;
                    }
                    busyCleanup = true;
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer deleted) {
                            if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                            busyCleanup = false;
                            int count = deleted != null ? deleted : 0;
                            loadSummary();
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Cleared " + count + " test order(s)").show();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                            busyCleanup = false;
                            BulletinFactory.of(EveAdminPremiumHubFragment.this)
                                    .createErrorBulletin(message != null ? message : "Clear failed").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.clearTestOrders(token)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create();

        confirmInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                View btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                if (btn != null) {
                    boolean ok = s != null && "DELETE".equals(s.toString().trim());
                    btn.setEnabled(ok);
                    btn.setAlpha(ok ? 1f : 0.4f);
                }
            }
        });
        dialog.setOnShowListener(di -> {
            View btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (btn != null) {
                btn.setEnabled(false);
                btn.setAlpha(0.4f);
            }
        });
        showDialog(dialog);
    }
}
