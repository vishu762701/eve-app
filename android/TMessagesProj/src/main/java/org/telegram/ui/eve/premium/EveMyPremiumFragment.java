/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.premium;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Student-facing My Premium screen built purely with official Telegram UI components.
 * Displays active Global and Exam-Specific grants, localized Google Play Billing plan cards
 * (prioritizing suggestedPlanIds when opened from a locked exam/feature), and hides
 * UPI QR / manual UTR checkout whenever checkoutMode is "play_billing".
 */
public class EveMyPremiumFragment extends BaseFragment implements EvePlayBillingClient.Listener {

    private static final int ID_RETRY = 100;
    private static final int ID_STATUS_BANNER = 101;
    private static final int ID_RESTORE_PURCHASES = 102;
    private static final int ID_LEGACY_UPI_CHECKOUT = 103;
    private static final int BASE_GRANT_ID = 400;
    private static final int BASE_PLAN_ID = 800;

    private final String lockedFeature;
    private final String lockedExamId;
    private final List<String> suggestedPlanIds;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EvePlayBillingClient billingClient;
    @Nullable private EvePremiumRepository.PremiumSnapshot snapshot;
    private final List<EvePremiumRepository.CatalogPlan> orderedPlans = new ArrayList<>();
    private final Map<String, String> localizedPrices = new HashMap<>();

    private boolean loading = true;
    private boolean verifyingPurchase = false;
    private boolean destroyed = false;
    private String statusMessage = "";
    private String errorText = "";

    public EveMyPremiumFragment() {
        this(null, null, null);
    }

    public EveMyPremiumFragment(@Nullable EvePremiumRepository.PaywallInfo paywall) {
        this(
                paywall != null ? paywall.feature : null,
                paywall != null ? paywall.examId : null,
                paywall != null ? paywall.suggestedPlanIds : null
        );
    }

    public EveMyPremiumFragment(
            @Nullable String lockedFeature,
            @Nullable String lockedExamId,
            @Nullable List<String> suggestedPlanIds) {
        this.lockedFeature = lockedFeature != null ? lockedFeature : "";
        this.lockedExamId = lockedExamId != null ? lockedExamId : "";
        this.suggestedPlanIds = suggestedPlanIds != null ? new ArrayList<>(suggestedPlanIds) : new ArrayList<>();
    }

    @Override protected boolean useSimpleActionBar() { return true; }
    @Override protected boolean useFadeDrawableForActionBar() { return false; }
    @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
    @Override public boolean isSupportEdgeToEdge() { return true; }
    @Override public boolean drawEdgeNavigationBar() { return false; }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        snapshot = EvePremiumRepository.getInstance().getCachedSnapshot();
        if (snapshot != null) reorderPlans(snapshot.plan);

        billingClient = new EvePlayBillingClient(context, this);
        chrome = EveAdminUiChrome.setup(
                this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                "My Premium",
                !lockedExamId.isEmpty() ? ("Unlock " + lockedExamId) : "Plans & membership",
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override public void onItemClick(int id) { if (id == -1) finishFragment(); }
                },
                null
        );
        listView = chrome.listView;
        fragmentView = chrome.rootView;
        reload();
        return chrome.rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (billingClient != null && snapshot != null && snapshot.plan != null && snapshot.plan.isPlayBillingMode()) {
            billingClient.recoverPendingPurchases();
        }
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (billingClient != null) {
            billingClient.dispose();
            billingClient = null;
        }
        super.onFragmentDestroy();
    }

    private void reload() {
        loading = snapshot == null;
        errorText = "";
        updateList();
        EvePremiumRepository.getInstance().loadSnapshot((data, err) -> {
            if (destroyed) return;
            loading = false;
            if (err != null || data == null) {
                errorText = err != null ? err : "Unable to load Premium plans.";
                updateList();
                return;
            }
            snapshot = data;
            errorText = "";
            reorderPlans(data.plan);
            if (billingClient != null && data.plan.isPlayBillingMode() && !orderedPlans.isEmpty()) {
                billingClient.connectAndQuery(orderedPlans);
            }
            updateList();
        });
    }

    private void reorderPlans(@Nullable EvePremiumRepository.PlanDetails plan) {
        orderedPlans.clear();
        if (plan == null) return;
        orderedPlans.addAll(plan.plans);
        if (!suggestedPlanIds.isEmpty()) {
            Collections.sort(orderedPlans, new Comparator<EvePremiumRepository.CatalogPlan>() {
                @Override
                public int compare(EvePremiumRepository.CatalogPlan a, EvePremiumRepository.CatalogPlan b) {
                    int ia = suggestedPlanIds.indexOf(a.id);
                    int ib = suggestedPlanIds.indexOf(b.id);
                    if (ia >= 0 && ib >= 0) return Integer.compare(ia, ib);
                    if (ia >= 0) return -1;
                    if (ib >= 0) return 1;
                    return Integer.compare(a.sortOrder, b.sortOrder);
                }
            });
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private String formatExpiry(@Nullable Long expMs, boolean isLifetime) {
        if (isLifetime) return "Lifetime";
        if (expMs == null || expMs <= 0L) return "Active";
        return "Valid till " + new SimpleDateFormat("dd MMM yyyy", Locale.US).format(new Date(expMs));
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (verifyingPurchase || !statusMessage.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_STATUS_BANNER,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_info,
                    verifyingPurchase ? "Verifying with Server..." : "Purchase Status",
                    verifyingPurchase ? "Confirming your Google Play purchase securely..." : statusMessage,
                    null
            ));
        }

        if (!errorText.isEmpty() && snapshot == null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry, "Retry Loading Plans", errorText, "Retry"));
        }

        if (loading && snapshot == null) {
            for (int i = 0; i < 4; i++) items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }

        if (snapshot == null) return;

        // 1. Active Grants section
        List<EvePremiumRepository.GrantItem> grants = snapshot.status != null ? snapshot.status.grants : Collections.emptyList();
        items.add(UItem.asHeader("Your Membership"));
        if (snapshot.status != null && snapshot.status.isPremium && grants.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_GRANT_ID,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.settings_premium,
                    snapshot.status.planName.isEmpty() ? "EVE Premium" : snapshot.status.planName,
                    formatExpiry(snapshot.status.expiresAt, snapshot.status.isLifetime),
                    "ACTIVE"
            ));
        } else if (!grants.isEmpty()) {
            for (int i = 0; i < grants.size(); i++) {
                EvePremiumRepository.GrantItem g = grants.get(i);
                boolean active = "ACTIVE".equalsIgnoreCase(g.effectiveStatus) || "QUEUED".equalsIgnoreCase(g.effectiveStatus);
                String scopeLabel = "EXAM".equalsIgnoreCase(g.scopeType) ? ("Exam Pass: " + g.scopeExamId) : "All Exams (Global)";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_GRANT_ID + i,
                        active ? IconBackgroundColors.GREEN.top : IconBackgroundColors.GRAY.top,
                        active ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.GRAY.bottom,
                        R.drawable.settings_premium,
                        g.planName,
                        scopeLabel + " • " + formatExpiry(g.expiresAt, g.isLifetime),
                        g.effectiveStatus
                ));
            }
        } else {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_GRANT_ID,
                    IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.settings_premium,
                    "Free Plan",
                    !lockedFeature.isEmpty()
                            ? ("Upgrade to unlock " + lockedFeature.replace('_', ' '))
                            : "Choose a plan below to unlock mock tests and analytics",
                    "FREE"
            ));
        }
        items.add(UItem.asShadow(null));

        // 2. Plans catalog (Play Billing localized price when available)
        items.add(UItem.asHeader("Available Plans"));
        if (orderedPlans.isEmpty()) {
            items.add(UItem.asShadow("No active plans are currently available. Please check back soon."));
        } else {
            for (int i = 0; i < orderedPlans.size(); i++) {
                EvePremiumRepository.CatalogPlan p = orderedPlans.get(i);
                boolean recommended = !suggestedPlanIds.isEmpty() && suggestedPlanIds.contains(p.id);
                String localized = localizedPrices.get(p.googlePlayProductId);
                String priceLabel = !TextUtils.isEmpty(localized) ? localized : ("\u20B9" + p.priceInr);
                String scopeTag = "EXAM".equalsIgnoreCase(p.scopeType) ? ("Exam: " + p.scopeExamId) : "All Exams";
                String durationTag = p.isLifetime ? "Lifetime" : (p.durationDays + " days");
                StringBuilder sub = new StringBuilder(scopeTag).append(" • ").append(durationTag);
                if (p.discountPct > 0) sub.append(" • ").append(p.discountPct).append("% off");
                if (!p.description.isEmpty()) sub.append("\n").append(p.description);
                String actionLabel = snapshot.plan.isPlayBillingMode()
                        ? ("Continue with Google Play • " + priceLabel)
                        : ("Buy • " + priceLabel);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_PLAN_ID + i,
                        recommended ? IconBackgroundColors.GREEN.top : IconBackgroundColors.BLUE.top,
                        recommended ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.BLUE.bottom,
                        R.drawable.settings_premium,
                        p.name + (recommended ? " (Recommended)" : (!p.badgeText.isEmpty() ? " [" + p.badgeText + "]" : "")),
                        sub.toString(),
                        priceLabel
                ));
                items.add(UItem.asShadow(actionLabel + (p.benefits.isEmpty() ? "" : "\n" + TextUtils.join(" • ", p.benefits))));
            }
        }

        // Strict Hard Constraint #2: never show direct UPI QR / UTR checkout when checkoutMode == play_billing.
        if (snapshot.plan.isPlayBillingMode()) {
            items.add(UItem.asButton(ID_RESTORE_PURCHASES, R.drawable.msg_retry, "Restore / Sync Google Play Purchases").accent());
            items.add(UItem.asShadow("Payments are securely processed and verified via Google Play Billing."));
        } else if (snapshot.plan.qrEnabled || snapshot.plan.upiEnabled) {
            items.add(UItem.asButton(ID_LEGACY_UPI_CHECKOUT, R.drawable.msg_payment_card, "Continue with UPI / QR").accent());
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_RESTORE_PURCHASES) {
            if (billingClient != null) {
                statusMessage = "Checking Google Play for pending purchases...";
                updateList();
                billingClient.recoverPendingPurchases();
            }
        } else if (item.id == ID_LEGACY_UPI_CHECKOUT) {
            startLegacyUpiOrder();
        } else {
            int idx = item.id - BASE_PLAN_ID;
            if (idx >= 0 && idx < orderedPlans.size()) {
                EvePremiumRepository.CatalogPlan plan = orderedPlans.get(idx);
                if (snapshot != null && snapshot.plan.isPlayBillingMode()) {
                    launchPlayPurchase(plan);
                } else {
                    startLegacyUpiOrder();
                }
            }
        }
    }

    private void launchPlayPurchase(EvePremiumRepository.CatalogPlan plan) {
        Activity act = getParentActivity();
        if (act == null || billingClient == null) return;
        EveUserProfile profile = EveAuthManager.getInstance().getCachedProfile();
        String userId = profile != null && profile.uid != null ? profile.uid.trim() : "";
        if (userId.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("Sign in to your EVE account before purchasing.").show();
            return;
        }
        billingClient.launchPurchase(act, plan, userId);
    }

    private void startLegacyUpiOrder() {
        if (snapshot == null || snapshot.plan.isPlayBillingMode()) return;
        EvePremiumRepository.getInstance().createOrder("qr", (order, err) -> {
            if (destroyed) return;
            if (err != null || order == null) {
                BulletinFactory.of(EveMyPremiumFragment.this).createErrorBulletin(err != null ? err : "Order creation failed.").show();
                return;
            }
            EvePremiumQrSheet.showStudentCheckout(EveMyPremiumFragment.this, order, () -> reload());
        });
    }

    @Override
    public void onProductsLoaded(Map<String, String> localizedPricesByProductId) {
        if (destroyed) return;
        localizedPrices.clear();
        localizedPrices.putAll(localizedPricesByProductId);
        updateList();
    }

    @Override
    public void onVerificationStarted(String productId) {
        if (destroyed) return;
        verifyingPurchase = true;
        statusMessage = "";
        updateList();
    }

    @Override
    public void onPurchaseVerified(EvePremiumRepository.PlayVerifyResult result) {
        if (destroyed) return;
        verifyingPurchase = false;
        statusMessage = result.entitlementActivated ? "EVE Premium activated!" : "Membership synced.";
        BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, statusMessage).show();
        reload();
    }

    @Override
    public void onBillingPending(String message) {
        if (destroyed) return;
        verifyingPurchase = false;
        statusMessage = message;
        updateList();
    }

    @Override
    public void onBillingError(String message) {
        if (destroyed) return;
        verifyingPurchase = false;
        statusMessage = message;
        BulletinFactory.of(this).createErrorBulletin(message).show();
        updateList();
    }
}
