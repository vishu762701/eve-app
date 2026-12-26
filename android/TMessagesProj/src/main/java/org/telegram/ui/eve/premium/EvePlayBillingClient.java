package org.telegram.ui.eve.premium;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.AccountIdentifiers;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.ProductDetailsResponseListener;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesResponseListener;
import com.android.billingclient.api.PurchasesUpdatedListener;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryProductDetailsResult;
import com.android.billingclient.api.QueryPurchasesParams;

import org.telegram.messenger.FileLog;
import org.telegram.ui.eve.storage.EveStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure Java 8 Google Play Billing 8.0.0 client for EVE Premium.
 * Never activates entitlements locally without server-side POST /api/premium/play/verify confirmation,
 * binds every purchase/recovery callback to its immutable originating identity,
 * and never logs raw purchaseToken values.
 */
public final class EvePlayBillingClient implements PurchasesUpdatedListener {

    public interface Listener {
        void onProductsLoaded(Map<String, String> localizedPricesByProductId);
        void onVerificationStarted(String productId);
        void onPurchaseVerified(EvePremiumRepository.PlayVerifyResult result);
        void onBillingPending(String message);
        void onBillingError(String message);
    }

    private final Context appContext;
    private final Listener listener;
    private final EvePremiumRepository repository;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, ProductDetails> productDetailsById = new HashMap<>();
    private final Map<String, EvePremiumRepository.CatalogPlan> planByProductId = new HashMap<>();
    private final Set<String> inFlightVerificationKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private BillingClient billingClient;
    @Nullable private volatile EvePremiumRepository.PremiumIdentity boundIdentity;
    private volatile long billingScopeEpoch = 0L;
    private boolean connecting = false;
    private boolean disposed = false;
    private int reconnectAttempt = 0;

    public EvePlayBillingClient(@NonNull Context context, @NonNull Listener listener) {
        this(context, listener, EvePremiumRepository.getInstance(), true);
    }

    public EvePlayBillingClient(
            @NonNull Context context,
            @NonNull Listener listener,
            @NonNull EvePremiumRepository repository,
            boolean initBilling) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        this.repository = repository;
        this.boundIdentity = repository.captureCurrentIdentity();
        if (initBilling) {
            initBillingClient();
        }
    }

    public void updateIdentity(@Nullable EvePremiumRepository.PremiumIdentity identity) {
        this.billingScopeEpoch++;
        this.boundIdentity = identity;
        this.inFlightVerificationKeys.clear();
    }

    public long getBillingScopeEpoch() {
        return billingScopeEpoch;
    }

    private boolean isScopeActive(@Nullable EvePremiumRepository.PremiumIdentity captured, long capturedEpoch) {
        return !disposed
                && capturedEpoch == billingScopeEpoch
                && captured != null
                && captured.isValidForPrivateData()
                && repository.isIdentityCurrent(captured);
    }

    private void initBillingClient() {
        PendingPurchasesParams pendingParams = PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build();
        billingClient = BillingClient.newBuilder(appContext)
                .setListener(this)
                .enablePendingPurchases(pendingParams)
                .enableAutoServiceReconnection()
                .build();
    }

    public void connectAndQuery(@NonNull List<EvePremiumRepository.CatalogPlan> catalogPlans) {
        if (disposed || billingClient == null) return;
        final EvePremiumRepository.PremiumIdentity captured = boundIdentity;
        final long capturedEpoch = billingScopeEpoch;
        planByProductId.clear();
        for (EvePremiumRepository.CatalogPlan p : catalogPlans) {
            if (!p.googlePlayProductId.isEmpty()) {
                planByProductId.put(p.googlePlayProductId, p);
            }
        }
        if (billingClient.isReady()) {
            queryAllProducts(capturedEpoch);
            recoverPendingPurchases();
            return;
        }
        if (connecting) return;
        connecting = true;
        billingClient.startConnection(new BillingClientStateListener() {
            @Override
            public void onBillingSetupFinished(@NonNull BillingResult billingResult) {
                connecting = false;
                if (disposed || capturedEpoch != billingScopeEpoch) return;
                if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK) {
                    reconnectAttempt = 0;
                    queryAllProducts(capturedEpoch);
                    if (isScopeActive(captured, capturedEpoch)) {
                        recoverPendingPurchases();
                    }
                } else {
                    FileLog.e("EvePlayBillingClient: setup failed code=" + billingResult.getResponseCode());
                    postError("Google Play Billing unavailable (code " + billingResult.getResponseCode() + ").", capturedEpoch);
                }
            }

            @Override
            public void onBillingServiceDisconnected() {
                connecting = false;
                if (disposed || reconnectAttempt >= 3) return;
                reconnectAttempt++;
                long delayMs = reconnectAttempt * 2000L;
                mainHandler.postDelayed(() -> {
                    if (!disposed) {
                        connectAndQuery(new ArrayList<>(planByProductId.values()));
                    }
                }, delayMs);
            }
        });
    }

    private void queryAllProducts(long capturedEpoch) {
        if (disposed || billingClient == null || !billingClient.isReady()) return;
        List<QueryProductDetailsParams.Product> inappList = new ArrayList<>();
        List<QueryProductDetailsParams.Product> subsList = new ArrayList<>();
        for (EvePremiumRepository.CatalogPlan p : planByProductId.values()) {
            QueryProductDetailsParams.Product prod = QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(p.googlePlayProductId)
                    .setProductType(p.isSubscription() ? BillingClient.ProductType.SUBS : BillingClient.ProductType.INAPP)
                    .build();
            if (p.isSubscription()) subsList.add(prod);
            else inappList.add(prod);
        }
        final Map<String, String> prices = new HashMap<>();
        if (!inappList.isEmpty()) queryProductBatch(inappList, prices, capturedEpoch);
        if (!subsList.isEmpty()) queryProductBatch(subsList, prices, capturedEpoch);
    }

    private void queryProductBatch(List<QueryProductDetailsParams.Product> batch, Map<String, String> prices, long capturedEpoch) {
        QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
                .setProductList(batch)
                .build();
        billingClient.queryProductDetailsAsync(params, new ProductDetailsResponseListener() {
            @Override
            public void onProductDetailsResponse(
                    @NonNull BillingResult billingResult,
                    @NonNull QueryProductDetailsResult result) {
                if (disposed || capturedEpoch != billingScopeEpoch) return;
                if (billingResult.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                    FileLog.e("EvePlayBillingClient: queryProducts failed code=" + billingResult.getResponseCode());
                    return;
                }
                List<ProductDetails> detailsList = result.getProductDetailsList();
                if (detailsList != null) {
                    for (ProductDetails pd : detailsList) {
                        productDetailsById.put(pd.getProductId(), pd);
                        EvePremiumRepository.CatalogPlan plan = planByProductId.get(pd.getProductId());
                        String price = resolveLocalizedPrice(pd, plan != null ? plan.googlePlayBasePlanId : "");
                        if (price != null && !price.isEmpty()) {
                            prices.put(pd.getProductId(), price);
                        }
                    }
                }
                final Map<String, String> snapshot = new HashMap<>(prices);
                mainHandler.post(() -> {
                    if (!disposed && capturedEpoch == billingScopeEpoch) listener.onProductsLoaded(snapshot);
                });
            }
        });
    }

    @Nullable
    private String resolveLocalizedPrice(ProductDetails pd, String targetBasePlanId) {
        if (BillingClient.ProductType.INAPP.equals(pd.getProductType())) {
            ProductDetails.OneTimePurchaseOfferDetails oneTime = pd.getOneTimePurchaseOfferDetails();
            return oneTime != null ? oneTime.getFormattedPrice() : null;
        }
        List<ProductDetails.SubscriptionOfferDetails> offers = pd.getSubscriptionOfferDetails();
        if (offers == null || offers.isEmpty()) return null;
        ProductDetails.SubscriptionOfferDetails chosen = findMatchingSubOffer(offers, targetBasePlanId);
        if (chosen == null) return null;
        List<ProductDetails.PricingPhase> phases = chosen.getPricingPhases().getPricingPhaseList();
        return phases.isEmpty() ? null : phases.get(phases.size() - 1).getFormattedPrice();
    }

    @Nullable
    private ProductDetails.SubscriptionOfferDetails findMatchingSubOffer(
            List<ProductDetails.SubscriptionOfferDetails> offers,
            String basePlanId) {
        if (basePlanId != null && !basePlanId.isEmpty()) {
            for (ProductDetails.SubscriptionOfferDetails offer : offers) {
                if (basePlanId.equals(offer.getBasePlanId())) {
                    return offer;
                }
            }
        }
        return offers.get(0);
    }

    public boolean launchPurchase(
            @NonNull Activity activity,
            @NonNull EvePremiumRepository.CatalogPlan plan,
            @NonNull String userId) {
        EvePremiumRepository.PremiumIdentity current = repository.captureCurrentIdentity();
        String cleanUserId = userId.trim();
        if (!current.isValidForPrivateData() || cleanUserId.isEmpty() || !cleanUserId.equals(current.uid)) {
            postError("Sign in to your active EVE account before purchasing.", billingScopeEpoch);
            return false;
        }
        return launchPurchase(activity, plan, current);
    }

    public boolean launchPurchase(
            @NonNull Activity activity,
            @NonNull EvePremiumRepository.CatalogPlan plan,
            @NonNull EvePremiumRepository.PremiumIdentity identity) {
        final long capturedEpoch = billingScopeEpoch;
        if (!isScopeActive(identity, capturedEpoch)) {
            postError("Active account changed. Please reopen Plans & membership.", capturedEpoch);
            return false;
        }
        if (billingClient == null || !billingClient.isReady()) {
            postError("Google Play Store is connecting. Please try again.", capturedEpoch);
            return false;
        }
        if (plan.googlePlayProductId.isEmpty()) {
            postError("This plan is not yet linked to a Google Play product.", capturedEpoch);
            return false;
        }
        ProductDetails details = productDetailsById.get(plan.googlePlayProductId);
        if (details == null) {
            postError("Product details are still loading from Google Play. Please retry in a moment.", capturedEpoch);
            return false;
        }
        BillingFlowParams.ProductDetailsParams.Builder pdBuilder =
                BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details);
        if (BillingClient.ProductType.SUBS.equals(details.getProductType())) {
            List<ProductDetails.SubscriptionOfferDetails> offers = details.getSubscriptionOfferDetails();
            if (offers == null || offers.isEmpty()) {
                postError("No active subscription offer found in Google Play.", capturedEpoch);
                return false;
            }
            ProductDetails.SubscriptionOfferDetails chosen = findMatchingSubOffer(offers, plan.googlePlayBasePlanId);
            if (chosen == null) {
                postError("Subscription base plan is unavailable.", capturedEpoch);
                return false;
            }
            pdBuilder.setOfferToken(chosen.getOfferToken());
        }

        this.boundIdentity = identity;
        BillingFlowParams flowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(Collections.singletonList(pdBuilder.build()))
                .setObfuscatedAccountId(identity.uid)
                .build();
        BillingResult launchResult = billingClient.launchBillingFlow(activity, flowParams);
        if (launchResult.getResponseCode() != BillingClient.BillingResponseCode.OK) {
            postError("Could not start Google Play checkout (code " + launchResult.getResponseCode() + ").", capturedEpoch);
            return false;
        }
        return true;
    }

    public void recoverPendingPurchases() {
        final EvePremiumRepository.PremiumIdentity captured = boundIdentity;
        final long capturedEpoch = billingScopeEpoch;
        if (!isScopeActive(captured, capturedEpoch) || billingClient == null || !billingClient.isReady()) return;
        queryPurchasesForType(BillingClient.ProductType.INAPP, captured, capturedEpoch);
        queryPurchasesForType(BillingClient.ProductType.SUBS, captured, capturedEpoch);
    }

    private void queryPurchasesForType(
            String productType,
            @NonNull EvePremiumRepository.PremiumIdentity captured,
            long capturedEpoch) {
        QueryPurchasesParams params = QueryPurchasesParams.newBuilder()
                .setProductType(productType)
                .build();
        billingClient.queryPurchasesAsync(params, new PurchasesResponseListener() {
            @Override
            public void onQueryPurchasesResponse(@NonNull BillingResult billingResult, @NonNull List<Purchase> purchases) {
                handleQueryPurchasesResponse(billingResult, purchases, productType, captured, capturedEpoch);
            }
        });
    }

    public void handleQueryPurchasesResponse(
            @NonNull BillingResult billingResult,
            @NonNull List<Purchase> purchases,
            @NonNull String productType,
            @NonNull EvePremiumRepository.PremiumIdentity captured,
            long capturedEpoch) {
        if (!isScopeActive(captured, capturedEpoch)
                || billingResult.getResponseCode() != BillingClient.BillingResponseCode.OK) {
            return;
        }
        for (Purchase p : purchases) {
            // Recover ALL PURCHASED items regardless of acknowledgement state so server-side
            // missing settlements and pending acknowledgements can both reconcile safely.
            if (p.getPurchaseState() == Purchase.PurchaseState.PURCHASED) {
                verifyWithServer(p, productType, captured, capturedEpoch);
            }
        }
    }

    @Override
    public void onPurchasesUpdated(@NonNull BillingResult billingResult, @Nullable List<Purchase> purchases) {
        final EvePremiumRepository.PremiumIdentity captured = boundIdentity;
        final long capturedEpoch = billingScopeEpoch;
        if (!isScopeActive(captured, capturedEpoch)) {
            return;
        }
        int code = billingResult.getResponseCode();
        if (code == BillingClient.BillingResponseCode.USER_CANCELED) {
            return;
        }
        if (code != BillingClient.BillingResponseCode.OK || purchases == null) {
            postError("Purchase did not complete (code " + code + ").", capturedEpoch);
            return;
        }
        for (Purchase purchase : purchases) {
            int state = purchase.getPurchaseState();
            if (state == Purchase.PurchaseState.PENDING) {
                mainHandler.post(() -> {
                    if (isScopeActive(captured, capturedEpoch)) {
                        listener.onBillingPending("Payment is pending in Google Play. Your plan will unlock once confirmed.");
                    }
                });
            } else if (state == Purchase.PurchaseState.PURCHASED) {
                List<String> products = purchase.getProducts();
                String productId = (products != null && !products.isEmpty()) ? products.get(0) : "";
                EvePremiumRepository.CatalogPlan plan = planByProductId.get(productId);
                String kind = (plan != null && plan.isSubscription())
                        ? BillingClient.ProductType.SUBS
                        : BillingClient.ProductType.INAPP;
                verifyWithServer(purchase, kind, captured, capturedEpoch);
            }
        }
    }

    void verifyWithServer(
            @NonNull Purchase purchase,
            @NonNull String productType,
            @NonNull EvePremiumRepository.PremiumIdentity captured,
            long capturedEpoch) {
        if (!isScopeActive(captured, capturedEpoch)) {
            return;
        }
        AccountIdentifiers identifiers = purchase.getAccountIdentifiers();
        String purchaseAccountId = identifiers != null && identifiers.getObfuscatedAccountId() != null
                ? identifiers.getObfuscatedAccountId().trim()
                : "";
        if (!purchaseAccountId.isEmpty() && !purchaseAccountId.equals(captured.uid)) {
            // Leave unresolved purchase untouched in Google Play for its rightful owner.
            FileLog.d("EvePlayBillingClient: skipped purchase verification due to account mismatch");
            return;
        }
        List<String> products = purchase.getProducts();
        String productId = (products != null && !products.isEmpty()) ? products.get(0) : "";
        if (productId.isEmpty()) {
            postError("Purchase is missing product ID.", capturedEpoch);
            return;
        }
        String purchaseToken = purchase.getPurchaseToken() != null ? purchase.getPurchaseToken().trim() : "";
        if (purchaseToken.isEmpty()) {
            postError("Purchase is missing verification token.", capturedEpoch);
            return;
        }
        // Store only SHA-256 digest in memory; never log or retain raw purchaseToken.
        String tokenDigest = EveStorage.buildOwnerScopeToken(purchaseToken);
        final String dedupeKey = capturedEpoch + "|" + captured.cacheKey() + "|" + productType + "|" + productId + "|" + tokenDigest;
        if (!inFlightVerificationKeys.add(dedupeKey)) {
            return;
        }
        EvePremiumRepository.CatalogPlan plan = planByProductId.get(productId);
        String kind = BillingClient.ProductType.SUBS.equals(productType) ? "subscription" : "product";
        mainHandler.post(() -> {
            if (isScopeActive(captured, capturedEpoch)) {
                listener.onVerificationStarted(productId);
            }
        });
        try {
            repository.verifyPlayPurchase(
                    captured,
                    productId,
                    purchaseToken,
                    plan != null ? plan.googlePlayBasePlanId : "",
                    plan != null ? plan.id : "",
                    kind,
                    appContext.getPackageName(),
                    (result, error) -> {
                        inFlightVerificationKeys.remove(dedupeKey);
                        if (!isScopeActive(captured, capturedEpoch)) return;
                        if (error != null || result == null) {
                            listener.onBillingError(error != null ? error : "Purchase verification failed.");
                        } else {
                            listener.onPurchaseVerified(result);
                        }
                    }
            );
        } catch (Throwable t) {
            inFlightVerificationKeys.remove(dedupeKey);
            postError("Purchase verification could not start.", capturedEpoch);
        }
    }

    private void postError(String message, long capturedEpoch) {
        mainHandler.post(() -> {
            if (!disposed && capturedEpoch == billingScopeEpoch) listener.onBillingError(message);
        });
    }

    public void dispose() {
        disposed = true;
        billingScopeEpoch++;
        boundIdentity = null;
        inFlightVerificationKeys.clear();
        mainHandler.removeCallbacksAndMessages(null);
        if (billingClient != null) {
            try {
                billingClient.endConnection();
            } catch (Throwable ignored) {
            }
            billingClient = null;
        }
    }
}
