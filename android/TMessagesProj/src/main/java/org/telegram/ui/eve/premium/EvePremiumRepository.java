package org.telegram.ui.eve.premium;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Repository for EVE-controlled Premium plans, multi-grant student entitlements,
 * server gates, Google Play Billing verification, and structured PREMIUM_REQUIRED paywalls.
 */
public final class EvePremiumRepository {

    public static final class CatalogPlan {
        public final String id;
        public final String slug;
        public final String name;
        public final String description;
        public final long pricePaise;
        @Nullable public final Long compareAtPricePaise;
        public final int priceInr;
        public final int discountPct;
        public final String currency;
        public final int durationDays;
        public final boolean isLifetime;
        public final String scopeType;
        public final String scopeExamId;
        public final String googlePlayProductId;
        public final String googlePlayBasePlanId;
        public final String badgeText;
        public final List<String> benefits;
        public final int sortOrder;

        public CatalogPlan(
                String id,
                String slug,
                String name,
                String description,
                long pricePaise,
                @Nullable Long compareAtPricePaise,
                int priceInr,
                int discountPct,
                String currency,
                int durationDays,
                boolean isLifetime,
                String scopeType,
                String scopeExamId,
                String googlePlayProductId,
                String googlePlayBasePlanId,
                String badgeText,
                List<String> benefits,
                int sortOrder) {
            this.id = id != null ? id : "default";
            this.slug = slug != null ? slug : "";
            this.name = name != null && !name.isEmpty() ? name : "EVE Premium";
            this.description = description != null ? description : "";
            this.pricePaise = pricePaise;
            this.compareAtPricePaise = compareAtPricePaise;
            this.priceInr = priceInr;
            this.discountPct = discountPct;
            this.currency = currency != null ? currency : "INR";
            this.durationDays = durationDays;
            this.isLifetime = isLifetime;
            this.scopeType = "EXAM".equalsIgnoreCase(scopeType) ? "EXAM" : "GLOBAL";
            this.scopeExamId = scopeExamId != null ? scopeExamId : "";
            this.googlePlayProductId = googlePlayProductId != null ? googlePlayProductId : "";
            this.googlePlayBasePlanId = googlePlayBasePlanId != null ? googlePlayBasePlanId : "";
            this.badgeText = badgeText != null ? badgeText : "";
            this.benefits = benefits != null ? benefits : Collections.emptyList();
            this.sortOrder = sortOrder;
        }

        public boolean isSubscription() {
            return !googlePlayBasePlanId.isEmpty();
        }
    }

    public static final class PremiumGates {
        public final int freeAttemptsPerTest;
        public final boolean lockTopicTests;
        public final boolean lockPyqTests;
        public final boolean lockExplanations;
        public final boolean lockRankAnalytics;
        public final boolean lockCutoffAnalytics;

        public PremiumGates(
                int freeAttemptsPerTest,
                boolean lockTopicTests,
                boolean lockPyqTests,
                boolean lockExplanations,
                boolean lockRankAnalytics,
                boolean lockCutoffAnalytics) {
            this.freeAttemptsPerTest = Math.max(0, freeAttemptsPerTest);
            this.lockTopicTests = lockTopicTests;
            this.lockPyqTests = lockPyqTests;
            this.lockExplanations = lockExplanations;
            this.lockRankAnalytics = lockRankAnalytics;
            this.lockCutoffAnalytics = lockCutoffAnalytics;
        }

        public static PremiumGates defaults() {
            return new PremiumGates(3, false, false, false, false, false);
        }
    }

    public static final class GrantItem {
        public final String id;
        public final String planId;
        public final String planName;
        public final String scopeType;
        public final String scopeExamId;
        public final long startsAt;
        @Nullable public final Long expiresAt;
        public final boolean isLifetime;
        public final String status;
        public final String effectiveStatus;
        public final String source;

        public GrantItem(
                String id,
                String planId,
                String planName,
                String scopeType,
                String scopeExamId,
                long startsAt,
                @Nullable Long expiresAt,
                boolean isLifetime,
                String status,
                String effectiveStatus,
                String source) {
            this.id = id != null ? id : "";
            this.planId = planId != null ? planId : "default";
            this.planName = planName != null ? planName : "EVE Premium";
            this.scopeType = "EXAM".equalsIgnoreCase(scopeType) ? "EXAM" : "GLOBAL";
            this.scopeExamId = scopeExamId != null ? scopeExamId : "";
            this.startsAt = startsAt;
            this.expiresAt = expiresAt;
            this.isLifetime = isLifetime;
            this.status = status != null ? status : "ACTIVE";
            this.effectiveStatus = effectiveStatus != null ? effectiveStatus : this.status;
            this.source = source != null ? source : "";
        }
    }

    public static final class PaywallInfo {
        public final String feature;
        public final String examId;
        public final List<String> suggestedPlanIds;
        public final String message;

        public PaywallInfo(String feature, String examId, List<String> suggestedPlanIds, String message) {
            this.feature = feature != null ? feature : "";
            this.examId = examId != null ? examId : "";
            this.suggestedPlanIds = suggestedPlanIds != null ? suggestedPlanIds : Collections.emptyList();
            this.message = message != null ? message : "Upgrade to EVE Premium to unlock this feature.";
        }

        @Nullable
        public static PaywallInfo tryParse(int httpStatus, @Nullable String jsonBody) {
            if (httpStatus != 403 || jsonBody == null || jsonBody.trim().isEmpty()) {
                return null;
            }
            try {
                JSONObject root = new JSONObject(jsonBody);
                String code = root.optString("code", "");
                if (!"PREMIUM_REQUIRED".equalsIgnoreCase(code) && !"EVE_PREMIUM_REQUIRED".equalsIgnoreCase(code)) {
                    return null;
                }
                List<String> planIds = new ArrayList<>();
                JSONArray arr = root.optJSONArray("suggestedPlanIds");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String id = arr.optString(i, "").trim();
                        if (!id.isEmpty()) planIds.add(id);
                    }
                }
                return new PaywallInfo(
                        root.optString("feature", ""),
                        root.optString("examId", ""),
                        planIds,
                        root.optString("error", "Upgrade to EVE Premium to unlock this feature.")
                );
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static final class PlanDetails {
        public final boolean isEnabled;
        public final String planId;
        public final String planName;
        public final int priceInr;
        public final String currency;
        public final int durationDays;
        public final boolean isLifetime;
        public final String description;
        public final List<String> benefits;
        public final boolean qrEnabled;
        public final boolean upiEnabled;
        public final int sessionExpiryMinutes;
        public final String checkoutMode;
        public final List<CatalogPlan> plans;
        public final PremiumGates gates;

        public PlanDetails(
                boolean isEnabled,
                String planId,
                String planName,
                int priceInr,
                String currency,
                int durationDays,
                boolean isLifetime,
                String description,
                List<String> benefits,
                boolean qrEnabled,
                boolean upiEnabled,
                int sessionExpiryMinutes) {
            this(isEnabled, planId, planName, priceInr, currency, durationDays, isLifetime,
                    description, benefits, qrEnabled, upiEnabled, sessionExpiryMinutes,
                    "play_billing", Collections.emptyList(), PremiumGates.defaults());
        }

        public PlanDetails(
                boolean isEnabled,
                String planId,
                String planName,
                int priceInr,
                String currency,
                int durationDays,
                boolean isLifetime,
                String description,
                List<String> benefits,
                boolean qrEnabled,
                boolean upiEnabled,
                int sessionExpiryMinutes,
                String checkoutMode,
                List<CatalogPlan> plans,
                PremiumGates gates) {
            this.isEnabled = isEnabled;
            this.planId = planId != null ? planId : "default";
            this.planName = planName != null && !planName.isEmpty() ? planName : "EVE Premium";
            this.priceInr = priceInr;
            this.currency = currency != null ? currency : "INR";
            this.durationDays = durationDays;
            this.isLifetime = isLifetime;
            this.description = description != null ? description : "";
            this.benefits = benefits != null ? benefits : Collections.emptyList();
            this.qrEnabled = qrEnabled;
            this.upiEnabled = upiEnabled;
            this.sessionExpiryMinutes = sessionExpiryMinutes;
            this.checkoutMode = checkoutMode != null && !checkoutMode.trim().isEmpty()
                    ? checkoutMode.trim().toLowerCase()
                    : "play_billing";
            this.plans = plans != null ? plans : Collections.emptyList();
            this.gates = gates != null ? gates : PremiumGates.defaults();
        }

        public boolean isPlayBillingMode() {
            return !"legacy_upi".equalsIgnoreCase(checkoutMode);
        }
    }

    public static final class EntitlementStatus {
        public final boolean isPremium;
        public final String status;
        public final String planName;
        public final long activatedAt;
        public final Long expiresAt;
        public final boolean isLifetime;
        public final String source;
        public final boolean globalActive;
        public final List<GrantItem> grants;

        public EntitlementStatus(
                boolean isPremium,
                String status,
                String planName,
                long activatedAt,
                Long expiresAt,
                boolean isLifetime,
                String source) {
            this(isPremium, status, planName, activatedAt, expiresAt, isLifetime, source, isPremium, Collections.emptyList());
        }

        public EntitlementStatus(
                boolean isPremium,
                String status,
                String planName,
                long activatedAt,
                Long expiresAt,
                boolean isLifetime,
                String source,
                boolean globalActive,
                List<GrantItem> grants) {
            this.isPremium = isPremium;
            this.status = status != null ? status : "NONE";
            this.planName = planName != null ? planName : "";
            this.activatedAt = activatedAt;
            this.expiresAt = expiresAt;
            this.isLifetime = isLifetime;
            this.source = source != null ? source : "";
            this.globalActive = globalActive;
            this.grants = grants != null ? grants : Collections.emptyList();
        }
    }

    public static final class PremiumSnapshot {
        public final PlanDetails plan;
        public final EntitlementStatus status;

        public PremiumSnapshot(PlanDetails plan, EntitlementStatus status) {
            this.plan = plan;
            this.status = status;
        }
    }

    public static final class PaymentOrder {
        public final String orderId;
        public final String planName;
        public final int amount;
        public final String currency;
        public final String paymentMethod;
        public final long expiresAt;
        public final String upiUri;
        public final String qrData;

        public PaymentOrder(
                String orderId,
                String planName,
                int amount,
                String currency,
                String paymentMethod,
                long expiresAt,
                String upiUri,
                String qrData) {
            this.orderId = orderId;
            this.planName = planName;
            this.amount = amount;
            this.currency = currency;
            this.paymentMethod = paymentMethod;
            this.expiresAt = expiresAt;
            this.upiUri = upiUri;
            this.qrData = qrData;
        }
    }

    public static final class OrderStatusResult {
        public final String orderId;
        public final String status;
        public final boolean isPremium;

        public OrderStatusResult(String orderId, String status, boolean isPremium) {
            this.orderId = orderId;
            this.status = status;
            this.isPremium = isPremium;
        }
    }

    public static final class PlayVerifyResult {
        public final String orderId;
        public final boolean deduplicated;
        public final boolean entitlementActivated;
        public final EntitlementStatus status;

        public PlayVerifyResult(String orderId, boolean deduplicated, boolean entitlementActivated, EntitlementStatus status) {
            this.orderId = orderId;
            this.deduplicated = deduplicated;
            this.entitlementActivated = entitlementActivated;
            this.status = status;
        }
    }

    public interface Callback<T> {
        void onResult(T data, String error);
    }

    private static final String CACHE_KEY_SNAPSHOT = "eve_premium_snapshot_v1";
    private static volatile EvePremiumRepository instance;

    private final EveBackendClient client = new EveBackendClient();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile PremiumSnapshot cachedSnapshot;

    private EvePremiumRepository() {
        hydrateFromDiskCache();
    }

    public static EvePremiumRepository getInstance() {
        EvePremiumRepository local = instance;
        if (local == null) {
            synchronized (EvePremiumRepository.class) {
                local = instance;
                if (local == null) {
                    local = new EvePremiumRepository();
                    instance = local;
                }
            }
        }
        return local;
    }

    public PremiumSnapshot getCachedSnapshot() {
        if (cachedSnapshot == null) {
            hydrateFromDiskCache();
        }
        return cachedSnapshot;
    }

    public void cachePlanFromAdminConfig(org.telegram.ui.eve.admin.EveAdminModels.PremiumConfigModel cfg) {
        if (cfg == null) return;
        PlanDetails prevPlan = cachedSnapshot != null ? cachedSnapshot.plan : null;
        PlanDetails plan = new PlanDetails(
                cfg.isEnabled,
                "default",
                cfg.planName,
                cfg.priceInr,
                cfg.currency,
                cfg.durationDays,
                cfg.isLifetime,
                cfg.description,
                cfg.benefits,
                cfg.qrEnabled,
                cfg.upiEnabled,
                cfg.sessionExpiryMinutes,
                prevPlan != null ? prevPlan.checkoutMode : "play_billing",
                prevPlan != null ? prevPlan.plans : Collections.emptyList(),
                prevPlan != null ? prevPlan.gates : PremiumGates.defaults()
        );
        EntitlementStatus status = cachedSnapshot != null
                ? cachedSnapshot.status
                : resolveEffectiveEntitlement(null, isOwnerOrAdminUnlocked());
        cacheSnapshot(new PremiumSnapshot(plan, status));
    }

    private void hydrateFromDiskCache() {
        try {
            String raw = org.telegram.ui.eve.storage.EveStorage.getInstance(
                    org.telegram.messenger.UserConfig.selectedAccount).loadKvCache(CACHE_KEY_SNAPSHOT);
            if (!raw.trim().isEmpty()) {
                JSONObject root = new JSONObject(raw);
                PlanDetails plan = parsePlan(root.optJSONObject("plan"));
                EntitlementStatus status = resolveEffectiveEntitlement(
                        parseStatus(root.optJSONObject("status")),
                        isOwnerOrAdminUnlocked());
                cachedSnapshot = new PremiumSnapshot(plan, status);
            }
        } catch (Throwable ignored) {
        }
    }

    private void cacheSnapshot(PremiumSnapshot snapshot) {
        if (snapshot == null || snapshot.plan == null) return;
        cachedSnapshot = snapshot;
        try {
            JSONObject root = new JSONObject();
            JSONObject planObj = new JSONObject();
            planObj.put("isEnabled", snapshot.plan.isEnabled);
            planObj.put("planId", snapshot.plan.planId);
            planObj.put("planName", snapshot.plan.planName);
            planObj.put("priceInr", snapshot.plan.priceInr);
            planObj.put("currency", snapshot.plan.currency);
            planObj.put("durationDays", snapshot.plan.durationDays);
            planObj.put("isLifetime", snapshot.plan.isLifetime);
            planObj.put("description", snapshot.plan.description);
            planObj.put("checkoutMode", snapshot.plan.checkoutMode);
            JSONArray benefitsArr = new JSONArray();
            if (snapshot.plan.benefits != null) {
                for (String b : snapshot.plan.benefits) {
                    if (b != null && !b.trim().isEmpty()) benefitsArr.put(b.trim());
                }
            }
            planObj.put("benefits", benefitsArr);
            JSONArray catalogArr = new JSONArray();
            for (CatalogPlan cp : snapshot.plan.plans) {
                JSONObject cpo = new JSONObject();
                cpo.put("id", cp.id);
                cpo.put("slug", cp.slug);
                cpo.put("name", cp.name);
                cpo.put("description", cp.description);
                cpo.put("pricePaise", cp.pricePaise);
                cpo.put("compareAtPricePaise", cp.compareAtPricePaise != null ? cp.compareAtPricePaise : JSONObject.NULL);
                cpo.put("priceInr", cp.priceInr);
                cpo.put("discountPct", cp.discountPct);
                cpo.put("currency", cp.currency);
                cpo.put("durationDays", cp.durationDays);
                cpo.put("isLifetime", cp.isLifetime);
                cpo.put("scopeType", cp.scopeType);
                cpo.put("scopeExamId", cp.scopeExamId);
                cpo.put("googlePlayProductId", cp.googlePlayProductId);
                cpo.put("googlePlayBasePlanId", cp.googlePlayBasePlanId);
                cpo.put("badgeText", cp.badgeText);
                cpo.put("sortOrder", cp.sortOrder);
                JSONArray cpBenefits = new JSONArray();
                for (String s : cp.benefits) cpBenefits.put(s);
                cpo.put("benefits", cpBenefits);
                catalogArr.put(cpo);
            }
            planObj.put("plans", catalogArr);
            planObj.put("qrEnabled", snapshot.plan.qrEnabled);
            planObj.put("upiEnabled", snapshot.plan.upiEnabled);
            planObj.put("sessionExpiryMinutes", snapshot.plan.sessionExpiryMinutes);
            root.put("plan", planObj);

            JSONObject statusObj = new JSONObject();
            if (snapshot.status != null) {
                statusObj.put("isPremium", snapshot.status.isPremium);
                statusObj.put("globalActive", snapshot.status.globalActive);
                statusObj.put("status", snapshot.status.status);
                statusObj.put("planName", snapshot.status.planName);
                statusObj.put("activatedAt", snapshot.status.activatedAt);
                statusObj.put("expiresAt", snapshot.status.expiresAt != null ? snapshot.status.expiresAt.longValue() : JSONObject.NULL);
                statusObj.put("isLifetime", snapshot.status.isLifetime);
                statusObj.put("source", snapshot.status.source);
                JSONArray grantsArr = new JSONArray();
                for (GrantItem g : snapshot.status.grants) {
                    JSONObject go = new JSONObject();
                    go.put("id", g.id);
                    go.put("planId", g.planId);
                    go.put("planName", g.planName);
                    go.put("scopeType", g.scopeType);
                    go.put("scopeExamId", g.scopeExamId);
                    go.put("startsAt", g.startsAt);
                    go.put("expiresAt", g.expiresAt != null ? g.expiresAt.longValue() : JSONObject.NULL);
                    go.put("isLifetime", g.isLifetime);
                    go.put("status", g.status);
                    go.put("effectiveStatus", g.effectiveStatus);
                    go.put("source", g.source);
                    grantsArr.put(go);
                }
                statusObj.put("grants", grantsArr);
            }
            root.put("status", statusObj);
            org.telegram.ui.eve.storage.EveStorage.getInstance(
                    org.telegram.messenger.UserConfig.selectedAccount).saveKvCache(CACHE_KEY_SNAPSHOT, root.toString(), true);
        } catch (Throwable ignored) {
        }
    }

    public boolean isOwnerOrAdminUnlocked() {
        return EveAdminConfig.hasEvePremiumAccess();
    }

    public static EntitlementStatus resolveEffectiveEntitlement(EntitlementStatus serverStatus, boolean isAdminOrOwner) {
        if (isAdminOrOwner) {
            if (serverStatus != null && serverStatus.isPremium) {
                return serverStatus;
            }
            return new EntitlementStatus(true, "ACTIVE", "EVE Owner Access", 0L, null, true, "OWNER", true, Collections.emptyList());
        }
        return serverStatus != null
                ? serverStatus
                : new EntitlementStatus(false, "NONE", "", 0L, null, false, "", false, Collections.emptyList());
    }

    public void loadSnapshot(Callback<PremiumSnapshot> callback) {
        final boolean ownerUnlocked = isOwnerOrAdminUnlocked();
        EveAuthManager.getInstance().ensureStudentToken(org.telegram.messenger.UserConfig.selectedAccount, false, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                loadPublicPlanOnly(callback, ownerUnlocked);
                return;
            }
            executor.execute(() -> {
                try {
                    PlanDetails plan = parsePlan(client.getJsonRoot("/api/premium/plan", token).optJSONObject("data"));
                    EntitlementStatus serverStatus = parseStatus(client.getJsonRoot("/api/premium/status", token).optJSONObject("data"));
                    EntitlementStatus effective = resolveEffectiveEntitlement(serverStatus, isOwnerOrAdminUnlocked());
                    PremiumSnapshot snapshot = new PremiumSnapshot(plan, effective);
                    cacheSnapshot(snapshot);
                    post(callback, snapshot, null);
                } catch (Throwable t) {
                    FileLog.e("EvePremiumRepository: loadSnapshot failed", t);
                    if (isOwnerOrAdminUnlocked()) {
                        post(callback, new PremiumSnapshot(
                                new PlanDetails(false, "default", "EVE Owner Access", 0, "INR", 0, true,
                                        "All EVE Premium exam and analytics features are unlocked for this Owner/Admin account.",
                                        Collections.singletonList("Unlimited eligible mock test reattempts & full Owner access"),
                                        false, false, 10, "play_billing", Collections.emptyList(), PremiumGates.defaults()),
                                resolveEffectiveEntitlement(null, true)
                        ), null);
                        return;
                    }
                    post(callback, null, t.getMessage() != null ? t.getMessage() : "Unable to load EVE Premium details.");
                }
            });
        });
    }

    public void verifyPlayPurchase(
            String productId,
            String purchaseToken,
            @Nullable String basePlanId,
            @Nullable String planId,
            String kind,
            @Nullable String packageName,
            Callback<PlayVerifyResult> callback) {
        EveAuthManager.getInstance().ensureStudentToken(org.telegram.messenger.UserConfig.selectedAccount, false, (token, err) -> {
            if (token == null || token.trim().isEmpty()) {
                post(callback, null, err != null && !err.isEmpty() ? err : "Sign in to verify your purchase.");
                return;
            }
            executor.execute(() -> {
                try {
                    JSONObject body = new JSONObject();
                    body.put("productId", productId != null ? productId : "");
                    // Never log raw purchaseToken.
                    body.put("purchaseToken", purchaseToken != null ? purchaseToken : "");
                    if (basePlanId != null && !basePlanId.trim().isEmpty()) body.put("basePlanId", basePlanId.trim());
                    if (planId != null && !planId.trim().isEmpty()) body.put("planId", planId.trim());
                    if (kind != null && !kind.trim().isEmpty()) body.put("kind", kind.trim());
                    if (packageName != null && !packageName.trim().isEmpty()) body.put("packageName", packageName.trim());

                    JSONObject root = client.postJsonRoot("/api/premium/play/verify", token, body);
                    JSONObject d = root.optJSONObject("data");
                    if (d == null) {
                        post(callback, null, "Invalid verification response.");
                        return;
                    }
                    EntitlementStatus newStatus = parseStatus(d.optJSONObject("status"));
                    if (d.has("grants")) {
                        newStatus = new EntitlementStatus(
                                newStatus.isPremium, newStatus.status, newStatus.planName,
                                newStatus.activatedAt, newStatus.expiresAt, newStatus.isLifetime,
                                newStatus.source, newStatus.globalActive, parseGrants(d.optJSONArray("grants"))
                        );
                    }
                    PlanDetails existingPlan = cachedSnapshot != null ? cachedSnapshot.plan : parsePlan(null);
                    cacheSnapshot(new PremiumSnapshot(existingPlan, resolveEffectiveEntitlement(newStatus, isOwnerOrAdminUnlocked())));
                    post(callback, new PlayVerifyResult(
                            d.optString("orderId", ""),
                            d.optBoolean("deduplicated", false),
                            d.optBoolean("entitlementActivated", false),
                            newStatus
                    ), null);
                } catch (Throwable t) {
                    FileLog.e("EvePremiumRepository: Play verify failed (product=" + productId + ")");
                    post(callback, null, t.getMessage() != null ? t.getMessage() : "Could not verify Google Play purchase.");
                }
            });
        });
    }

    private void loadPublicPlanOnly(Callback<PremiumSnapshot> callback, boolean ownerUnlocked) {
        executor.execute(() -> post(callback, new PremiumSnapshot(
                new PlanDetails(false, "default", ownerUnlocked ? "EVE Owner Access" : "EVE Premium", 99, "INR", 30, ownerUnlocked,
                        ownerUnlocked
                                ? "All EVE Premium features are unlocked for your Owner/Admin account."
                                : "Sign in with EVE Cloud Account to view your plan & entitlement.",
                        Collections.singletonList("Unlimited eligible mock test reattempts"),
                        false, false, 10, "play_billing", Collections.emptyList(), PremiumGates.defaults()),
                resolveEffectiveEntitlement(
                        new EntitlementStatus(false, "SIGNED_OUT", "", 0L, null, false, ""),
                        ownerUnlocked)
        ), null));
    }

    public void createOrder(String paymentMethod, Callback<PaymentOrder> callback) {
        createOrderInternal(paymentMethod, true, callback);
    }

    private void createOrderInternal(String paymentMethod, boolean allowRetryOn401, Callback<PaymentOrder> callback) {
        EveAuthManager auth = EveAuthManager.getInstance();
        auth.ensureStudentToken(org.telegram.messenger.UserConfig.selectedAccount, !allowRetryOn401, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                post(callback, null, errorMessage != null && !errorMessage.isEmpty()
                        ? errorMessage
                        : "Authentication token unavailable.");
                return;
            }
            executor.execute(() -> {
                try {
                    JSONObject body = new JSONObject();
                    body.put("paymentMethod", paymentMethod);
                    JSONObject root = client.postJsonRoot("/api/premium/orders/create", token, body);
                    JSONObject d = root.optJSONObject("data");
                    if (d == null) {
                        post(callback, null, "Invalid payment order response.");
                        return;
                    }
                    post(callback, new PaymentOrder(
                            d.optString("orderId", ""),
                            d.optString("planName", "EVE Premium"),
                            d.optInt("amount", 0),
                            d.optString("currency", "INR"),
                            d.optString("paymentMethod", paymentMethod),
                            d.optLong("expiresAt", 0L),
                            d.optString("upiUri", ""),
                            d.optString("qrData", "")
                    ), null);
                } catch (EveBackendClient.BackendException be) {
                    if (be.unauthorized && allowRetryOn401) {
                        createOrderInternal(paymentMethod, false, callback);
                        return;
                    }
                    post(callback, null, be.getMessage() != null ? be.getMessage() : "Unable to create payment order.");
                } catch (Throwable t) {
                    post(callback, null, t.getMessage() != null ? t.getMessage() : "Unable to create payment order.");
                }
            });
        });
    }

    public void checkOrderStatus(String orderId, Callback<OrderStatusResult> callback) {
        EveAuthManager.getInstance().ensureStudentToken(org.telegram.messenger.UserConfig.selectedAccount, false, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                post(callback, null, errorMessage != null && !errorMessage.isEmpty()
                        ? errorMessage
                        : "Authentication token unavailable.");
                return;
            }
            executor.execute(() -> {
                try {
                    JSONObject root = client.getJsonRoot("/api/premium/orders/" + orderId + "/status", token);
                    JSONObject d = root.optJSONObject("data");
                    if (d == null) {
                        post(callback, null, "Order status unavailable.");
                        return;
                    }
                    post(callback, new OrderStatusResult(
                            d.optString("orderId", orderId),
                            d.optString("status", "CREATED"),
                            d.optBoolean("isPremium", false)
                    ), null);
                } catch (Throwable t) {
                    post(callback, null, t.getMessage() != null ? t.getMessage() : "Unable to check payment status.");
                }
            });
        });
    }

    public static Bitmap generateQrBitmap(String content, int sizePx) {
        return generateQrBitmap(content, sizePx, Color.rgb(20, 27, 41), Color.WHITE);
    }

    public static BitMatrix encodeUpiQrMatrix(String content) throws Exception {
        if (content == null || content.trim().isEmpty()) return null;
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.H);
        hints.put(EncodeHintType.MARGIN, 0);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        return new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints);
    }

    public static Bitmap generateQrBitmap(String content, int sizePx, int fgColor, int bgColor) {
        if (content == null || content.trim().isEmpty() || sizePx <= 0) return null;
        try {
            BitMatrix matrix = encodeUpiQrMatrix(content);
            if (matrix == null) return null;
            int modules = Math.max(matrix.getWidth(), matrix.getHeight());
            if (modules <= 0) return null;
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            if (bmp == null) return null;
            Canvas canvas = new Canvas(bmp);
            canvas.drawColor(Color.TRANSPARENT);

            Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            cardPaint.setColor(bgColor);
            float cardRadius = sizePx * 0.06f;
            canvas.drawRoundRect(new RectF(0f, 0f, sizePx, sizePx), cardRadius, cardRadius, cardPaint);

            float quietPad = sizePx * 0.065f;
            float drawArea = sizePx - (quietPad * 2f);
            float cellSize = drawArea / (float) modules;
            Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            dotPaint.setColor(fgColor);
            float centerCutoutRadiusModules = modules * 0.145f;
            float centerModule = modules / 2f;

            for (int y = 0; y < modules; y++) {
                for (int x = 0; x < modules; x++) {
                    if (!matrix.get(x, y) || isInsideFinderPattern(x, y, modules)) continue;
                    float dx = (x + 0.5f) - centerModule;
                    float dy = (y + 0.5f) - centerModule;
                    if (Math.hypot(dx, dy) <= centerCutoutRadiusModules) continue;
                    canvas.drawCircle(quietPad + (x + 0.5f) * cellSize, quietPad + (y + 0.5f) * cellSize, cellSize * 0.43f, dotPaint);
                }
            }
            drawRoundedFinder(canvas, dotPaint, cardPaint, quietPad, quietPad, cellSize);
            drawRoundedFinder(canvas, dotPaint, cardPaint, quietPad + (modules - 7) * cellSize, quietPad, cellSize);
            drawRoundedFinder(canvas, dotPaint, cardPaint, quietPad, quietPad + (modules - 7) * cellSize, cellSize);

            float badgeCx = sizePx / 2f;
            float badgeCy = sizePx / 2f;
            canvas.drawCircle(badgeCx, badgeCy, sizePx * 0.088f, cardPaint);
            Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            accentPaint.setColor(Color.rgb(36, 129, 204));
            canvas.drawCircle(badgeCx, badgeCy, sizePx * 0.072f, accentPaint);

            Paint symbolPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            symbolPaint.setColor(Color.WHITE);
            symbolPaint.setTextAlign(Paint.Align.CENTER);
            symbolPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            symbolPaint.setTextSize(sizePx * 0.072f * 1.18f);
            Paint.FontMetrics fm = symbolPaint.getFontMetrics();
            canvas.drawText("\u20B9", badgeCx, badgeCy - (fm.ascent + fm.descent) / 2f, symbolPaint);
            return bmp;
        } catch (Throwable t) {
            try { FileLog.e("EvePremiumRepository: QR generation failed", t); } catch (Throwable ignored) {}
            return null;
        }
    }

    private static boolean isInsideFinderPattern(int x, int y, int modules) {
        return (x < 7 && y < 7) || (x >= modules - 7 && y < 7) || (x < 7 && y >= modules - 7);
    }

    private static void drawRoundedFinder(Canvas canvas, Paint fg, Paint bg, float left, float top, float cell) {
        float outerSize = 7f * cell;
        canvas.drawRoundRect(new RectF(left, top, left + outerSize, top + outerSize), cell * 2.0f, cell * 2.0f, fg);
        canvas.drawRoundRect(new RectF(left + cell, top + cell, left + 6f * cell, top + 6f * cell), cell * 1.25f, cell * 1.25f, bg);
        canvas.drawRoundRect(new RectF(left + 2f * cell, top + 2f * cell, left + 5f * cell, top + 5f * cell), cell * 0.85f, cell * 0.85f, fg);
    }

    private static List<GrantItem> parseGrants(@Nullable JSONArray arr) {
        List<GrantItem> grants = new ArrayList<>();
        if (arr == null) return grants;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject g = arr.optJSONObject(i);
            if (g == null) continue;
            Long exp = g.isNull("expiresAt") ? null : g.optLong("expiresAt", 0L);
            grants.add(new GrantItem(
                    g.optString("id", ""),
                    g.optString("planId", "default"),
                    g.optString("planName", "EVE Premium"),
                    g.optString("scopeType", "GLOBAL"),
                    g.optString("scopeExamId", ""),
                    g.optLong("startsAt", 0L),
                    exp,
                    g.optBoolean("isLifetime", false),
                    g.optString("status", "ACTIVE"),
                    g.optString("effectiveStatus", g.optString("status", "ACTIVE")),
                    g.optString("source", "")
            ));
        }
        return grants;
    }

    private static PlanDetails parsePlan(@Nullable JSONObject d) {
        if (d == null) {
            return new PlanDetails(false, "default", "EVE Premium", 99, "INR", 30, false, "",
                    Collections.emptyList(), false, false, 10, "play_billing", Collections.emptyList(), PremiumGates.defaults());
        }
        List<String> benefits = new ArrayList<>();
        JSONArray arr = d.optJSONArray("benefits");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String b = arr.optString(i, "").trim();
                if (!b.isEmpty()) benefits.add(b);
            }
        }
        List<CatalogPlan> catalog = new ArrayList<>();
        JSONArray pArr = d.optJSONArray("plans");
        if (pArr != null) {
            for (int i = 0; i < pArr.length(); i++) {
                JSONObject p = pArr.optJSONObject(i);
                if (p == null) continue;
                List<String> pb = new ArrayList<>();
                JSONArray pbArr = p.optJSONArray("benefits");
                if (pbArr != null) {
                    for (int j = 0; j < pbArr.length(); j++) {
                        String s = pbArr.optString(j, "").trim();
                        if (!s.isEmpty()) pb.add(s);
                    }
                }
                Long compareAt = p.isNull("compareAtPricePaise") ? null : p.optLong("compareAtPricePaise", 0L);
                if (compareAt != null && compareAt <= 0L) compareAt = null;
                catalog.add(new CatalogPlan(
                        p.optString("id", "default"),
                        p.optString("slug", ""),
                        p.optString("name", "EVE Premium"),
                        p.optString("description", ""),
                        p.optLong("pricePaise", p.optLong("priceInr", 99L) * 100L),
                        compareAt,
                        p.optInt("priceInr", 99),
                        p.optInt("discountPct", 0),
                        p.optString("currency", "INR"),
                        p.optInt("durationDays", 30),
                        p.optBoolean("isLifetime", false),
                        p.optString("scopeType", "GLOBAL"),
                        p.optString("scopeExamId", ""),
                        p.optString("googlePlayProductId", ""),
                        p.optString("googlePlayBasePlanId", ""),
                        p.optString("badgeText", ""),
                        pb,
                        p.optInt("sortOrder", i)
                ));
            }
        }
        JSONObject gObj = d.optJSONObject("gates");
        PremiumGates gates = gObj != null
                ? new PremiumGates(
                        gObj.optInt("freeAttemptsPerTest", 3),
                        gObj.optBoolean("lockTopicTests", false),
                        gObj.optBoolean("lockPyqTests", false),
                        gObj.optBoolean("lockExplanations", false),
                        gObj.optBoolean("lockRankAnalytics", false),
                        gObj.optBoolean("lockCutoffAnalytics", false))
                : PremiumGates.defaults();
        return new PlanDetails(
                d.optBoolean("isEnabled", false),
                d.optString("planId", "default"),
                d.optString("planName", "EVE Premium"),
                d.optInt("priceInr", 99),
                d.optString("currency", "INR"),
                d.optInt("durationDays", 30),
                d.optBoolean("isLifetime", false),
                d.optString("description", ""),
                benefits,
                d.optBoolean("qrEnabled", false),
                d.optBoolean("upiEnabled", false),
                d.optInt("sessionExpiryMinutes", 10),
                d.optString("checkoutMode", "play_billing"),
                catalog,
                gates
        );
    }

    private static EntitlementStatus parseStatus(@Nullable JSONObject d) {
        if (d == null) {
            return new EntitlementStatus(false, "NONE", "", 0L, null, false, "", false, Collections.emptyList());
        }
        Long expiresAt = d.isNull("expiresAt") ? null : d.optLong("expiresAt", 0L);
        boolean isPrem = d.optBoolean("isPremium", false);
        return new EntitlementStatus(
                isPrem,
                d.optString("status", "NONE"),
                d.optString("planName", ""),
                d.optLong("activatedAt", 0L),
                expiresAt,
                d.optBoolean("isLifetime", false),
                d.optString("source", ""),
                d.optBoolean("globalActive", isPrem),
                parseGrants(d.optJSONArray("grants"))
        );
    }

    private <T> void post(Callback<T> callback, T data, String error) {
        if (callback != null) {
            mainHandler.post(() -> callback.onResult(data, error));
        }
    }
}
