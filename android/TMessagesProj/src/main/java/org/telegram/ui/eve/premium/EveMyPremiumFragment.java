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
 * Displays active Global and Exam-Specific grants and localized Google Play Billing plan cards
 * (prioritizing suggestedPlanIds when opened from a locked exam/feature).
 */
public class EveMyPremiumFragment extends BaseFragment implements EvePlayBillingClient.Listener, EveAuthManager.SessionListener {

    private static final int ID_RETRY = 100;
    private static final int ID_STATUS_BANNER = 101;
    private static final int ID_RESTORE_PURCHASES = 102;
    private static final int BASE_GRANT_ID = 400;
    private static final int BASE_PLAN_ID = 800;

    private final String lockedFeature;
    private final String lockedExamId;
    private final List<String> suggestedPlanIds;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EvePlayBillingClient billingClient;
    @Nullable private EvePremiumRepository.PremiumIdentity activeIdentity;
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
        EvePremiumRepository repo = EvePremiumRepository.getInstance();
        activeIdentity = repo.captureCurrentIdentity();
        snapshot = repo.getCachedSnapshotForIdentity(activeIdentity);
        if (snapshot != null) reorderPlans(snapshot.plan);

        billingClient = new EvePlayBillingClient(context, this);
        billingClient.updateIdentity(activeIdentity);
        EveAuthManager.getInstance().addSessionListener(this);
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

    private void resetForIdentityChange(@Nullable EvePremiumRepository.PremiumIdentity nextIdentity) {
        activeIdentity = nextIdentity;
        snapshot = null;
        orderedPlans.clear();
        localizedPrices.clear();
        verifyingPurchase = false;
        statusMessage = "";
        errorText = "";
        loading = true;
        if (billingClient != null) {
            billingClient.updateIdentity(nextIdentity);
        }
        updateList();
    }

    private boolean isActiveIdentityCurrent() {
        return !destroyed && activeIdentity != null && EvePremiumRepository.getInstance().isIdentityCurrent(activeIdentity);
    }

    @Override
    public void onSessionChanged(
            boolean authenticated,
            @Nullable EveUserProfile profile,
            @androidx.annotation.NonNull org.telegram.ui.eve.auth.EveAuthCoordinator.SyncState syncState,
            @androidx.annotation.NonNull String diagnosticMessage) {
        if (destroyed) return;
        EvePremiumRepository.PremiumIdentity latest = EvePremiumRepository.getInstance().captureCurrentIdentity();
        if (!latest.matchesStrictly(activeIdentity)) {
            resetForIdentityChange(latest);
            reload();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (destroyed) return;
        EvePremiumRepository.PremiumIdentity latest = EvePremiumRepository.getInstance().captureCurrentIdentity();
        if (!latest.matchesStrictly(activeIdentity)) {
            resetForIdentityChange(latest);
            reload();
            return;
        }
        if (billingClient != null && snapshot != null && snapshot.plan != null && snapshot.plan.isPlayBillingMode() && isActiveIdentityCurrent()) {
            billingClient.recoverPendingPurchases();
        }
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        EveAuthManager.getInstance().removeSessionListener(this);
        snapshot = null;
        activeIdentity = null;
        if (billingClient != null) {
            billingClient.dispose();
            billingClient = null;
        }
        super.onFragmentDestroy();
    }

    private void reload() {
        final EvePremiumRepository repo = EvePremiumRepository.getInstance();
        final EvePremiumRepository.PremiumIdentity reqIdentity = repo.captureCurrentIdentity();
        if (!reqIdentity.matchesStrictly(activeIdentity)) {
            activeIdentity = reqIdentity;
            snapshot = null;
            orderedPlans.clear();
            localizedPrices.clear();
            verifyingPurchase = false;
            statusMessage = "";
            if (billingClient != null) {
                billingClient.updateIdentity(reqIdentity);
            }
        }
        loading = snapshot == null;
        errorText = "";
        updateList();
        repo.loadSnapshot(reqIdentity, (data, err) -> {
            if (destroyed || !reqIdentity.matchesStrictly(activeIdentity) || !repo.isIdentityCurrent(reqIdentity)) {
                return;
            }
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
                    R.drawable.eve_ic_fluent_info,
                    verifyingPurchase ? "Verifying with Server..." : "Purchase Status",
                    verifyingPurchase ? "Confirming your Google Play purchase securely..." : statusMessage,
                    null
            ));
        }

        if (!errorText.isEmpty() && snapshot == null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake, "Retry Loading Plans", errorText, "Retry"));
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

        // Play Store compliant: Google Play Billing only (legacy UPI/QR checkout removed).
        if (snapshot.plan.isPlayBillingMode()) {
            items.add(UItem.asButton(ID_RESTORE_PURCHASES, R.drawable.msg_retry, "Restore / Sync Google Play Purchases").accent());
            items.add(UItem.asShadow("Payments are securely processed and verified via Google Play Billing."));
        } else {
            items.add(UItem.asShadow("Google Play Billing is temporarily unavailable. Please check back soon."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_RESTORE_PURCHASES) {
            if (billingClient != null) {
                if (!isActiveIdentityCurrent()) {
                    resetForIdentityChange(EvePremiumRepository.getInstance().captureCurrentIdentity());
                    reload();
                    return;
                }
                statusMessage = "Checking Google Play for pending purchases...";
                updateList();
                billingClient.recoverPendingPurchases();
            }
        } else {
            int idx = item.id - BASE_PLAN_ID;
            if (idx >= 0 && idx < orderedPlans.size()) {
                EvePremiumRepository.CatalogPlan plan = orderedPlans.get(idx);
                if (snapshot != null && snapshot.plan.isPlayBillingMode()) {
                    launchPlayPurchase(plan);
                } else {
                    BulletinFactory.of(this).createErrorBulletin("Google Play Billing is currently unavailable.").show();
                }
            }
        }
    }

    private void launchPlayPurchase(EvePremiumRepository.CatalogPlan plan) {
        Activity act = getParentActivity();
        if (act == null || billingClient == null) return;
        EvePremiumRepository repo = EvePremiumRepository.getInstance();
        EvePremiumRepository.PremiumIdentity current = repo.captureCurrentIdentity();
        if (!current.isValidForPrivateData()) {
            BulletinFactory.of(this).createErrorBulletin("Sign in to your EVE account before purchasing.").show();
            return;
        }
        if (!current.matchesStrictly(activeIdentity)) {
            resetForIdentityChange(current);
            reload();
            BulletinFactory.of(this).createErrorBulletin("Account changed. Please review your active plan and try again.").show();
            return;
        }
        billingClient.launchPurchase(act, plan, current);
    }

    @Override
    public void onProductsLoaded(Map<String, String> localizedPricesByProductId) {
        if (!isActiveIdentityCurrent()) return;
        localizedPrices.clear();
        localizedPrices.putAll(localizedPricesByProductId);
        updateList();
    }

    @Override
    public void onVerificationStarted(String productId) {
        if (!isActiveIdentityCurrent()) return;
        verifyingPurchase = true;
        statusMessage = "";
        updateList();
    }

    @Override
    public void onPurchaseVerified(EvePremiumRepository.PlayVerifyResult result) {
        if (!isActiveIdentityCurrent()) return;
        verifyingPurchase = false;
        statusMessage = result.entitlementActivated ? "EVE Premium activated!" : "Membership synced.";
        BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, statusMessage).show();
        reload();
    }

    @Override
    public void onBillingPending(String message) {
        if (!isActiveIdentityCurrent()) return;
        verifyingPurchase = false;
        statusMessage = message;
        updateList();
    }

    @Override
    public void onBillingError(String message) {
        if (!isActiveIdentityCurrent()) return;
        verifyingPurchase = false;
        statusMessage = message;
        BulletinFactory.of(this).createErrorBulletin(message).show();
        updateList();
    }
}
