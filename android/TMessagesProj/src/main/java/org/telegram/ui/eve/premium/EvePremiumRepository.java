package org.telegram.ui.eve.premium;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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

    public static final class PremiumIdentity {
        public final int account;
        @NonNull public final String scopeKey;
        @NonNull public final String uid;
        public final long generation;
        public final boolean adminOrOwner;

        public PremiumIdentity(int account, @Nullable String scopeKey, @Nullable String uid, long generation, boolean adminOrOwner) {
            this.account = account;
            this.scopeKey = scopeKey != null ? scopeKey.trim() : "";
            this.uid = uid != null ? uid.trim() : "";
            this.generation = generation;
            this.adminOrOwner = adminOrOwner;
        }

        public boolean isValidForPrivateData() {
            return account >= 0 && !scopeKey.isEmpty() && !uid.isEmpty();
        }

        @NonNull
        public String cacheKey() {
            if (!isValidForPrivateData()) return "";
            return scopeKey + "|" + uid + "|" + (adminOrOwner ? "A" : "S");
        }

        @NonNull
        public String diskScopeKey() {
            if (!isValidForPrivateData()) return "";
            return scopeKey + "|" + uid;
        }

        public boolean matchesIdentityOnly(@Nullable PremiumIdentity other) {
            return other != null
                    && this.account == other.account
                    && this.scopeKey.equals(other.scopeKey)
                    && this.uid.equals(other.uid)
                    && this.adminOrOwner == other.adminOrOwner;
        }

        public boolean matchesStrictly(@Nullable PremiumIdentity other) {
            return matchesIdentityOnly(other) && this.generation == other.generation;
        }

        public static PremiumIdentity empty(int account, long generation) {
            return new PremiumIdentity(account, "", "", generation, false);
        }
    }

    public interface IdentitySource {
        @NonNull PremiumIdentity captureCurrent();
        @NonNull PremiumIdentity captureForAccount(int account);
    }

    public interface StoragePort {
        void runAsync(int account, @NonNull Runnable task);
        @NonNull String loadKv(int account, @NonNull String key);
        boolean saveKvChecked(int account, @NonNull String key, @NonNull String value, boolean userScoped);
        void deleteKv(int account, @NonNull String key);
        default boolean deleteKvChecked(int account, @NonNull String key) {
            deleteKv(account, key);
            return true;
        }
    }

    public interface NetworkPort {
        @NonNull JSONObject getJsonRoot(@NonNull String path, @NonNull String token) throws Exception;
        @NonNull JSONObject postJsonRoot(@NonNull String path, @NonNull String token, @NonNull JSONObject body) throws Exception;
    }

    public interface TokenProvider {
        void ensureToken(int account, boolean forceRefresh, @NonNull EveAuthManager.TokenCallback callback);
    }

    public interface Clock {
        long nowMs();
    }

    public interface MainPoster {
        void post(@NonNull Runnable r);
    }

    static final String LEGACY_CACHE_KEY_SNAPSHOT = "eve_premium_snapshot_v1";
    static final String CACHE_KEY_PUBLIC_PLAN_V2 = "eve_premium_public_plan_v2";
    static final String CACHE_KEY_ENTITLEMENT_V2_PREFIX = "eve_premium_entitlement_v2_";
    private static final int ENTITLEMENT_CACHE_SCHEMA_V2 = 2;

    private static volatile EvePremiumRepository instance;

    private final IdentitySource identitySource;
    private final StoragePort storagePort;
    private final NetworkPort networkPort;
    private final TokenProvider tokenProvider;
    private final ExecutorService executor;
    private final Clock clock;
    private final MainPoster mainPoster;

    private final AtomicLong invalidationEpoch = new AtomicLong(0L);
    private final AtomicLong publicPlanVersion = new AtomicLong(0L);
    private final ConcurrentHashMap<String, AtomicLong> serverVersionByKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, EntitlementStatus> privateStatusByKey = new ConcurrentHashMap<>();
    private final Set<String> hydratingEntitlementKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<Integer> hydratingPublicAccounts = Collections.newSetFromMap(new ConcurrentHashMap<>());
    @Nullable private volatile PlanDetails cachedPublicPlan;

    private EvePremiumRepository() {
        final EveBackendClient defaultClient = new EveBackendClient();
        this.identitySource = new IdentitySource() {
            @NonNull
            @Override
            public PremiumIdentity captureCurrent() {
                return captureForAccount(UserConfig.selectedAccount);
            }

            @NonNull
            @Override
            public PremiumIdentity captureForAccount(int account) {
                if (account < 0) return PremiumIdentity.empty(account, 0L);
                EveAuthManager auth = EveAuthManager.getInstance();
                long gen = auth.getAccountGeneration(account);
                String scope = EveAuthManager.resolveAccountScopeKey(account);
                String uid = auth.getUidForAccountSync(account);
                boolean adminOrOwner = (account == UserConfig.selectedAccount) && EveAdminConfig.hasEvePremiumAccess();
                return new PremiumIdentity(account, scope, uid, gen, adminOrOwner);
            }
        };
        this.storagePort = new StoragePort() {
            @Override
            public void runAsync(int account, @NonNull Runnable task) {
                EveStorage.getInstance(account).runOnStorageQueue(task);
            }

            @NonNull
            @Override
            public String loadKv(int account, @NonNull String key) {
                return EveStorage.getInstance(account).loadKvCache(key);
            }

            @Override
            public boolean saveKvChecked(int account, @NonNull String key, @NonNull String value, boolean userScoped) {
                return EveStorage.getInstance(account).saveKvCacheChecked(key, value, userScoped);
            }

            @Override
            public void deleteKv(int account, @NonNull String key) {
                EveStorage.getInstance(account).deleteKvCache(key);
            }

            @Override
            public boolean deleteKvChecked(int account, @NonNull String key) {
                return EveStorage.getInstance(account).deleteKvCacheChecked(key);
            }
        };
        this.networkPort = new NetworkPort() {
            @NonNull
            @Override
            public JSONObject getJsonRoot(@NonNull String path, @NonNull String token) throws Exception {
                return defaultClient.getJsonRoot(path, token);
            }

            @NonNull
            @Override
            public JSONObject postJsonRoot(@NonNull String path, @NonNull String token, @NonNull JSONObject body) throws Exception {
                return defaultClient.postJsonRoot(path, token, body);
            }
        };
        this.tokenProvider = (account, forceRefresh, callback) ->
                EveAuthManager.getInstance().ensureStudentToken(account, forceRefresh, callback);
        final AtomicInteger threadIdx = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(2, new ThreadFactory() {
            @Override
            public Thread newThread(@NonNull Runnable r) {
                Thread t = new Thread(r, "eve-premium-io-" + threadIdx.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
        this.clock = System::currentTimeMillis;
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        this.mainPoster = mainHandler::post;
    }

    private EvePremiumRepository(
            @NonNull IdentitySource identitySource,
            @NonNull StoragePort storagePort,
            @NonNull NetworkPort networkPort,
            @NonNull TokenProvider tokenProvider,
            @NonNull ExecutorService executor,
            @NonNull Clock clock,
            @NonNull MainPoster mainPoster) {
        this.identitySource = identitySource;
        this.storagePort = storagePort;
        this.networkPort = networkPort;
        this.tokenProvider = tokenProvider;
        this.executor = executor;
        this.clock = clock;
        this.mainPoster = mainPoster;
    }

    public static EvePremiumRepository createForTest(
            @NonNull IdentitySource identitySource,
            @NonNull StoragePort storagePort,
            @NonNull NetworkPort networkPort,
            @NonNull TokenProvider tokenProvider,
            @NonNull ExecutorService executor,
            @NonNull Clock clock,
            @NonNull MainPoster mainPoster) {
        return new EvePremiumRepository(identitySource, storagePort, networkPort, tokenProvider, executor, clock, mainPoster);
    }

    public static void setInstanceForTest(@Nullable EvePremiumRepository override) {
        synchronized (EvePremiumRepository.class) {
            instance = override;
        }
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

    @NonNull
    public PremiumIdentity captureCurrentIdentity() {
        return identitySource.captureCurrent();
    }

    public boolean isIdentityCurrent(@Nullable PremiumIdentity captured) {
        if (captured == null || !captured.isValidForPrivateData()) {
            return false;
        }
        PremiumIdentity current = identitySource.captureCurrent();
        return captured.matchesStrictly(current);
    }

    private static String buildEntitlementCacheKey(@NonNull String scopeKey, @NonNull String uid) {
        String token = EveStorage.buildOwnerScopeToken(scopeKey.trim() + "|" + uid.trim());
        if (token.isEmpty()) return "";
        return CACHE_KEY_ENTITLEMENT_V2_PREFIX + token;
    }

    private long getServerVersion(@NonNull String key) {
        AtomicLong val = serverVersionByKey.get(key);
        return val != null ? val.get() : 0L;
    }

    private void bumpServerVersion(@NonNull String key) {
        serverVersionByKey.computeIfAbsent(key, k -> new AtomicLong(0L)).incrementAndGet();
    }

    /**
     * Pure in-memory read. Never performs SQLite I/O or JSON parsing on the caller thread.
     * Schedules at most one deduplicated background disk hydration when missing.
     */
    @Nullable
    public PremiumSnapshot getCachedSnapshot() {
        return getCachedSnapshotForIdentity(captureCurrentIdentity());
    }

    @Nullable
    public PremiumSnapshot getCachedSnapshotForIdentity(@Nullable PremiumIdentity identity) {
        if (identity == null || !identity.isValidForPrivateData()) {
            PlanDetails publicPlan = cachedPublicPlan;
            if (identity != null && identity.account >= 0) {
                schedulePublicPlanHydration(identity.account);
            }
            if (publicPlan != null) {
                return new PremiumSnapshot(
                        publicPlan,
                        new EntitlementStatus(false, "SIGNED_OUT", "", 0L, null, false, "", false, Collections.emptyList())
                );
            }
            return null;
        }
        if (!isIdentityCurrent(identity)) {
            return null;
        }
        PlanDetails publicPlan = cachedPublicPlan;
        if (publicPlan == null) {
            schedulePublicPlanHydration(identity.account);
        }
        String key = identity.cacheKey();
        EntitlementStatus rawServerStatus = privateStatusByKey.get(key);
        if (rawServerStatus == null) {
            scheduleEntitlementHydration(identity);
            return null;
        }
        EntitlementStatus sanitized = sanitizeEntitlementForNow(rawServerStatus, clock.nowMs());
        EntitlementStatus effective = resolveEffectiveEntitlement(sanitized, identity.adminOrOwner);
        return new PremiumSnapshot(publicPlan != null ? publicPlan : defaultPlan(), effective);
    }

    /**
     * Updates only the shared public plan catalog in memory and off-main KV storage.
     * Never merges or persists any user's private entitlement status.
     */
    public void cachePlanFromAdminConfig(org.telegram.ui.eve.admin.EveAdminModels.PremiumConfigModel cfg) {
        if (cfg == null) return;
        PlanDetails prevPlan = cachedPublicPlan;
        final PlanDetails plan = new PlanDetails(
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
        final int account = captureCurrentIdentity().account;
        cachedPublicPlan = plan;
        final long writtenVersion = publicPlanVersion.incrementAndGet();
        if (account >= 0) {
            persistPublicPlanAsync(account, plan, writtenVersion);
        }
    }

    public void onAccountChanged() {
        invalidationEpoch.incrementAndGet();
        privateStatusByKey.clear();
        hydratingEntitlementKeys.clear();
        serverVersionByKey.clear();
    }

    public void clearOnSignOut() {
        invalidationEpoch.incrementAndGet();
        privateStatusByKey.clear();
        hydratingEntitlementKeys.clear();
        serverVersionByKey.clear();
        final int account = UserConfig.selectedAccount;
        if (account >= 0) {
            storagePort.runAsync(account, () -> {
                try {
                    storagePort.deleteKv(account, LEGACY_CACHE_KEY_SNAPSHOT);
                } catch (Throwable ignored) {
                }
            });
        }
    }

    public void clearForOwner(int account, @Nullable String scopeKey, @Nullable String uid) {
        invalidationEpoch.incrementAndGet();
        String cleanScope = scopeKey != null ? scopeKey.trim() : "";
        String cleanUid = uid != null ? uid.trim() : "";
        if (!cleanScope.isEmpty() && !cleanUid.isEmpty()) {
            String studentKey = cleanScope + "|" + cleanUid + "|S";
            String adminKey = cleanScope + "|" + cleanUid + "|A";
            privateStatusByKey.remove(studentKey);
            privateStatusByKey.remove(adminKey);
            hydratingEntitlementKeys.remove(studentKey);
            hydratingEntitlementKeys.remove(adminKey);
            serverVersionByKey.remove(studentKey);
            serverVersionByKey.remove(adminKey);
            final String diskKey = buildEntitlementCacheKey(cleanScope, cleanUid);
            if (account >= 0 && !diskKey.isEmpty()) {
                storagePort.runAsync(account, () -> {
                    try {
                        storagePort.deleteKv(account, diskKey);
                        storagePort.deleteKv(account, LEGACY_CACHE_KEY_SNAPSHOT);
                    } catch (Throwable ignored) {
                    }
                });
            }
        } else {
            privateStatusByKey.clear();
            hydratingEntitlementKeys.clear();
            serverVersionByKey.clear();
        }
    }

    /**
     * Synchronously removes in-memory and persisted private premium cache strictly for the
     * confirmed deleted owner on {@code account}. Must be invoked off the main thread.
     * Returns true only when required persistent deletions succeeded.
     */
    public boolean clearForDeletedOwnerChecked(int account, @Nullable String scopeKey, @Nullable String uid) {
        invalidationEpoch.incrementAndGet();
        String cleanScope = scopeKey != null ? scopeKey.trim() : "";
        String cleanUid = uid != null ? uid.trim() : "";
        if (account < 0 || cleanScope.isEmpty() || cleanUid.isEmpty()) {
            return false;
        }
        String studentKey = cleanScope + "|" + cleanUid + "|S";
        String adminKey = cleanScope + "|" + cleanUid + "|A";
        privateStatusByKey.remove(studentKey);
        privateStatusByKey.remove(adminKey);
        hydratingEntitlementKeys.remove(studentKey);
        hydratingEntitlementKeys.remove(adminKey);
        serverVersionByKey.remove(studentKey);
        serverVersionByKey.remove(adminKey);
        final String diskKey = buildEntitlementCacheKey(cleanScope, cleanUid);
        if (diskKey.isEmpty()) {
            return false;
        }
        try {
            boolean entDeleted = storagePort.deleteKvChecked(account, diskKey);
            boolean legacyDeleted = storagePort.deleteKvChecked(account, LEGACY_CACHE_KEY_SNAPSHOT);
            return entDeleted && legacyDeleted;
        } catch (Throwable t) {
            FileLog.e("EvePremiumRepository: clearForDeletedOwnerChecked failed", t);
            return false;
        }
    }

    public void clearForDeletedOwner(int account, @Nullable String scopeKey, @Nullable String uid) {
        clearForDeletedOwnerChecked(account, scopeKey, uid);
    }

    private void schedulePublicPlanHydration(final int account) {
        if (account < 0 || !hydratingPublicAccounts.add(account)) {
            return;
        }
        final long startVersion = publicPlanVersion.get();
        storagePort.runAsync(account, () -> {
            try {
                // Clean up obsolete legacy unbound snapshot without adopting it.
                String legacy = storagePort.loadKv(account, LEGACY_CACHE_KEY_SNAPSHOT);
                if (!legacy.trim().isEmpty()) {
                    storagePort.deleteKv(account, LEGACY_CACHE_KEY_SNAPSHOT);
                }
                String raw = storagePort.loadKv(account, CACHE_KEY_PUBLIC_PLAN_V2);
                if (!raw.trim().isEmpty()) {
                    PlanDetails parsed = parsePlan(new JSONObject(raw));
                    if (publicPlanVersion.get() == startVersion && cachedPublicPlan == null) {
                        cachedPublicPlan = parsed;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                hydratingPublicAccounts.remove(account);
            }
        });
    }

    private void scheduleEntitlementHydration(@NonNull final PremiumIdentity captured) {
        final String key = captured.cacheKey();
        if (key.isEmpty() || !hydratingEntitlementKeys.add(key)) {
            return;
        }
        final String diskKey = buildEntitlementCacheKey(captured.scopeKey, captured.uid);
        if (diskKey.isEmpty()) {
            hydratingEntitlementKeys.remove(key);
            return;
        }
        final long startEpoch = invalidationEpoch.get();
        final long startServerVersion = getServerVersion(key);
        storagePort.runAsync(captured.account, () -> {
            try {
                String legacy = storagePort.loadKv(captured.account, LEGACY_CACHE_KEY_SNAPSHOT);
                if (!legacy.trim().isEmpty()) {
                    storagePort.deleteKv(captured.account, LEGACY_CACHE_KEY_SNAPSHOT);
                }
                String raw = storagePort.loadKv(captured.account, diskKey);
                if (raw.trim().isEmpty()) {
                    return;
                }
                JSONObject envelope = new JSONObject(raw);
                int schema = envelope.optInt("schema", 0);
                String storedScope = envelope.optString("scopeKey", "").trim();
                String storedUid = envelope.optString("uid", "").trim();
                JSONObject statusObj = envelope.optJSONObject("status");
                if (schema != ENTITLEMENT_CACHE_SCHEMA_V2
                        || !captured.scopeKey.equals(storedScope)
                        || !captured.uid.equals(storedUid)
                        || statusObj == null) {
                    storagePort.deleteKv(captured.account, diskKey);
                    return;
                }
                EntitlementStatus parsed = parseStatus(statusObj);
                // Never restore synthetic Owner/Admin override from disk as a student entitlement.
                if ("OWNER".equalsIgnoreCase(parsed.source)) {
                    storagePort.deleteKv(captured.account, diskKey);
                    return;
                }
                EntitlementStatus sanitized = sanitizeEntitlementForNow(parsed, clock.nowMs());
                if (invalidationEpoch.get() != startEpoch
                        || getServerVersion(key) != startServerVersion
                        || !isIdentityCurrent(captured)) {
                    return;
                }
                privateStatusByKey.put(key, sanitized);
            } catch (Throwable ignored) {
            } finally {
                hydratingEntitlementKeys.remove(key);
            }
        });
    }

    private void persistPublicPlanAsync(final int account, @NonNull final PlanDetails plan, final long version) {
        if (account < 0) return;
        storagePort.runAsync(account, () -> {
            try {
                if (publicPlanVersion.get() != version) {
                    return;
                }
                storagePort.saveKvChecked(account, CACHE_KEY_PUBLIC_PLAN_V2, serializePlan(plan).toString(), false);
            } catch (Throwable ignored) {
            }
        });
    }

    private void persistEntitlementAsync(
            @NonNull final PremiumIdentity captured,
            @NonNull final EntitlementStatus rawServerStatus,
            final long writeEpoch,
            final long writeServerVersion) {
        if (!captured.isValidForPrivateData() || "OWNER".equalsIgnoreCase(rawServerStatus.source)) {
            return;
        }
        final String key = captured.cacheKey();
        final String diskKey = buildEntitlementCacheKey(captured.scopeKey, captured.uid);
        if (diskKey.isEmpty()) return;
        storagePort.runAsync(captured.account, () -> {
            try {
                if (invalidationEpoch.get() != writeEpoch
                        || getServerVersion(key) != writeServerVersion
                        || !isIdentityCurrent(captured)) {
                    return;
                }
                JSONObject envelope = new JSONObject();
                envelope.put("schema", ENTITLEMENT_CACHE_SCHEMA_V2);
                envelope.put("scopeKey", captured.scopeKey);
                envelope.put("uid", captured.uid);
                envelope.put("savedAtMs", clock.nowMs());
                envelope.put("status", serializeStatus(rawServerStatus));
                storagePort.saveKvChecked(captured.account, diskKey, envelope.toString(), true);
            } catch (Throwable ignored) {
            }
        });
    }

    private static JSONObject serializePlan(@NonNull PlanDetails plan) throws Exception {
        JSONObject planObj = new JSONObject();
        planObj.put("isEnabled", plan.isEnabled);
        planObj.put("planId", plan.planId);
        planObj.put("planName", plan.planName);
        planObj.put("priceInr", plan.priceInr);
        planObj.put("currency", plan.currency);
        planObj.put("durationDays", plan.durationDays);
        planObj.put("isLifetime", plan.isLifetime);
        planObj.put("description", plan.description);
        planObj.put("checkoutMode", plan.checkoutMode);
        JSONArray benefitsArr = new JSONArray();
        if (plan.benefits != null) {
            for (String b : plan.benefits) {
                if (b != null && !b.trim().isEmpty()) benefitsArr.put(b.trim());
            }
        }
        planObj.put("benefits", benefitsArr);
        JSONArray catalogArr = new JSONArray();
        for (CatalogPlan cp : plan.plans) {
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
        planObj.put("qrEnabled", plan.qrEnabled);
        planObj.put("upiEnabled", plan.upiEnabled);
        planObj.put("sessionExpiryMinutes", plan.sessionExpiryMinutes);
        if (plan.gates != null) {
            JSONObject gatesObj = new JSONObject();
            gatesObj.put("freeAttemptsPerTest", plan.gates.freeAttemptsPerTest);
            gatesObj.put("lockTopicTests", plan.gates.lockTopicTests);
            gatesObj.put("lockPyqTests", plan.gates.lockPyqTests);
            gatesObj.put("lockExplanations", plan.gates.lockExplanations);
            gatesObj.put("lockRankAnalytics", plan.gates.lockRankAnalytics);
            gatesObj.put("lockCutoffAnalytics", plan.gates.lockCutoffAnalytics);
            planObj.put("gates", gatesObj);
        }
        return planObj;
    }

    private static JSONObject serializeStatus(@NonNull EntitlementStatus status) throws Exception {
        JSONObject statusObj = new JSONObject();
        statusObj.put("isPremium", status.isPremium);
        statusObj.put("globalActive", status.globalActive);
        statusObj.put("status", status.status);
        statusObj.put("planName", status.planName);
        statusObj.put("activatedAt", status.activatedAt);
        statusObj.put("expiresAt", status.expiresAt != null ? status.expiresAt.longValue() : JSONObject.NULL);
        statusObj.put("isLifetime", status.isLifetime);
        statusObj.put("source", status.source);
        JSONArray grantsArr = new JSONArray();
        for (GrantItem g : status.grants) {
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
        return statusObj;
    }

    public boolean isOwnerOrAdminUnlocked() {
        return EveAdminConfig.hasEvePremiumAccess();
    }

    @NonNull
    public static EntitlementStatus sanitizeEntitlementForNow(@Nullable EntitlementStatus status, long nowMs) {
        if (status == null) {
            return new EntitlementStatus(false, "NONE", "", 0L, null, false, "", false, Collections.emptyList());
        }
        boolean hasActiveGrant = false;
        boolean hasAnyGrant = status.grants != null && !status.grants.isEmpty();
        List<GrantItem> cleanedGrants = new ArrayList<>();
        if (hasAnyGrant) {
            for (GrantItem g : status.grants) {
                if (g == null) continue;
                boolean revoked = "REVOKED".equalsIgnoreCase(g.status) || "REVOKED".equalsIgnoreCase(g.effectiveStatus);
                boolean markedExpired = "EXPIRED".equalsIgnoreCase(g.status) || "EXPIRED".equalsIgnoreCase(g.effectiveStatus);
                boolean timedExpired = !g.isLifetime && g.expiresAt != null && g.expiresAt.longValue() > 0L && g.expiresAt.longValue() <= nowMs;
                String effective = revoked ? "REVOKED" : ((markedExpired || timedExpired) ? "EXPIRED" : g.effectiveStatus);
                if (!revoked && !markedExpired && !timedExpired
                        && ("ACTIVE".equalsIgnoreCase(effective) || "QUEUED".equalsIgnoreCase(effective))) {
                    if ("ACTIVE".equalsIgnoreCase(effective)) {
                        hasActiveGrant = true;
                    }
                }
                cleanedGrants.add(new GrantItem(
                        g.id, g.planId, g.planName, g.scopeType, g.scopeExamId,
                        g.startsAt, g.expiresAt, g.isLifetime, g.status, effective, g.source
                ));
            }
        }
        boolean topRevoked = "REVOKED".equalsIgnoreCase(status.status);
        boolean topMarkedExpired = "EXPIRED".equalsIgnoreCase(status.status);
        boolean topTimedExpired = !status.isLifetime
                && status.expiresAt != null
                && status.expiresAt.longValue() > 0L
                && status.expiresAt.longValue() <= nowMs;
        if (topRevoked) {
            return new EntitlementStatus(false, "REVOKED", status.planName, status.activatedAt,
                    status.expiresAt, false, status.source, false, cleanedGrants);
        }
        if (topMarkedExpired || topTimedExpired || (status.isPremium && !status.isLifetime && hasAnyGrant && !hasActiveGrant)) {
            return new EntitlementStatus(false, "EXPIRED", status.planName, status.activatedAt,
                    status.expiresAt, false, status.source, false, cleanedGrants);
        }
        return new EntitlementStatus(
                status.isPremium, status.status, status.planName, status.activatedAt,
                status.expiresAt, status.isLifetime, status.source, status.globalActive, cleanedGrants
        );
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

    private void storeServerEntitlement(
            @NonNull PremiumIdentity captured,
            @Nullable PlanDetails updatedPlan,
            @NonNull EntitlementStatus sanitizedServerStatus) {
        if (!isIdentityCurrent(captured)) {
            return;
        }
        long writeEpoch = invalidationEpoch.get();
        if (updatedPlan != null) {
            cachedPublicPlan = updatedPlan;
            long planVer = publicPlanVersion.incrementAndGet();
            persistPublicPlanAsync(captured.account, updatedPlan, planVer);
        }
        if (!"OWNER".equalsIgnoreCase(sanitizedServerStatus.source)) {
            String key = captured.cacheKey();
            privateStatusByKey.put(key, sanitizedServerStatus);
            bumpServerVersion(key);
            long serverVer = getServerVersion(key);
            persistEntitlementAsync(captured, sanitizedServerStatus, writeEpoch, serverVer);
        }
    }

    public void loadSnapshot(Callback<PremiumSnapshot> callback) {
        loadSnapshot(captureCurrentIdentity(), callback);
    }

    public void loadSnapshot(@Nullable PremiumIdentity capturedIdentity, Callback<PremiumSnapshot> callback) {
        final PremiumIdentity captured = capturedIdentity != null ? capturedIdentity : captureCurrentIdentity();
        if (!captured.isValidForPrivateData()) {
            loadPublicPlanOnly(captured, callback);
            return;
        }
        if (!isIdentityCurrent(captured)) {
            return;
        }
        tokenProvider.ensureToken(captured.account, false, (token, errorMessage) -> {
            if (!isIdentityCurrent(captured)) {
                return;
            }
            if (token == null || token.trim().isEmpty()) {
                loadPublicPlanOnly(captured, callback);
                return;
            }
            executor.execute(() -> {
                if (!isIdentityCurrent(captured)) {
                    return;
                }
                try {
                    PlanDetails plan = parsePlan(networkPort.getJsonRoot("/api/premium/plan", token).optJSONObject("data"));
                    if (!isIdentityCurrent(captured)) {
                        return;
                    }
                    EntitlementStatus rawServerStatus = parseStatus(networkPort.getJsonRoot("/api/premium/status", token).optJSONObject("data"));
                    if (!isIdentityCurrent(captured)) {
                        return;
                    }
                    EntitlementStatus sanitized = sanitizeEntitlementForNow(rawServerStatus, clock.nowMs());
                    storeServerEntitlement(captured, plan, sanitized);
                    EntitlementStatus effective = resolveEffectiveEntitlement(sanitized, captured.adminOrOwner);
                    postIfCurrent(captured, callback, new PremiumSnapshot(plan, effective), null);
                } catch (Throwable t) {
                    FileLog.e("EvePremiumRepository: loadSnapshot failed", t);
                    if (!isIdentityCurrent(captured)) {
                        return;
                    }
                    if (captured.adminOrOwner) {
                        postIfCurrent(captured, callback, new PremiumSnapshot(
                                new PlanDetails(false, "default", "EVE Owner Access", 0, "INR", 0, true,
                                        "All EVE Premium exam and analytics features are unlocked for this Owner/Admin account.",
                                        Collections.singletonList("Unlimited eligible mock test reattempts & full Owner access"),
                                        false, false, 10, "play_billing", Collections.emptyList(), PremiumGates.defaults()),
                                resolveEffectiveEntitlement(null, true)
                        ), null);
                        return;
                    }
                    postIfCurrent(captured, callback, null, t.getMessage() != null ? t.getMessage() : "Unable to load EVE Premium details.");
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
        verifyPlayPurchase(captureCurrentIdentity(), productId, purchaseToken, basePlanId, planId, kind, packageName, callback);
    }

    public void verifyPlayPurchase(
            @Nullable PremiumIdentity capturedIdentity,
            String productId,
            String purchaseToken,
            @Nullable String basePlanId,
            @Nullable String planId,
            String kind,
            @Nullable String packageName,
            Callback<PlayVerifyResult> callback) {
        final PremiumIdentity captured = capturedIdentity;
        if (captured == null || !captured.isValidForPrivateData() || !isIdentityCurrent(captured)) {
            post(callback, null, "Sign in to verify your purchase for the active account.");
            return;
        }
        tokenProvider.ensureToken(captured.account, false, (token, err) -> {
            if (!isIdentityCurrent(captured)) {
                return;
            }
            if (token == null || token.trim().isEmpty()) {
                postIfCurrent(captured, callback, null, err != null && !err.isEmpty() ? err : "Sign in to verify your purchase.");
                return;
            }
            executor.execute(() -> {
                if (!isIdentityCurrent(captured)) {
                    return;
                }
                try {
                    JSONObject body = new JSONObject();
                    body.put("productId", productId != null ? productId : "");
                    // Never log raw purchaseToken.
                    body.put("purchaseToken", purchaseToken != null ? purchaseToken : "");
                    if (basePlanId != null && !basePlanId.trim().isEmpty()) body.put("basePlanId", basePlanId.trim());
                    if (planId != null && !planId.trim().isEmpty()) body.put("planId", planId.trim());
                    if (kind != null && !kind.trim().isEmpty()) body.put("kind", kind.trim());
                    if (packageName != null && !packageName.trim().isEmpty()) body.put("packageName", packageName.trim());

                    JSONObject root = networkPort.postJsonRoot("/api/premium/play/verify", token, body);
                    if (!isIdentityCurrent(captured)) {
                        return;
                    }
                    JSONObject d = root.optJSONObject("data");
                    if (d == null) {
                        postIfCurrent(captured, callback, null, "Invalid verification response.");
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
                    EntitlementStatus sanitized = sanitizeEntitlementForNow(newStatus, clock.nowMs());
                    storeServerEntitlement(captured, null, sanitized);
                    postIfCurrent(captured, callback, new PlayVerifyResult(
                            d.optString("orderId", ""),
                            d.optBoolean("deduplicated", false),
                            d.optBoolean("entitlementActivated", false),
                            sanitized
                    ), null);
                } catch (Throwable t) {
                    FileLog.e("EvePremiumRepository: Play verify failed (product=" + productId + ")");
                    postIfCurrent(captured, callback, null, t.getMessage() != null ? t.getMessage() : "Could not verify Google Play purchase.");
                }
            });
        });
    }

    private void loadPublicPlanOnly(@NonNull PremiumIdentity captured, Callback<PremiumSnapshot> callback) {
        final boolean hasPrivateIdentity = captured.isValidForPrivateData();
        final boolean ownerUnlocked = hasPrivateIdentity && isIdentityCurrent(captured) && captured.adminOrOwner;
        executor.execute(() -> {
            PremiumSnapshot snap = new PremiumSnapshot(
                    new PlanDetails(false, "default", ownerUnlocked ? "EVE Owner Access" : "EVE Premium", 99, "INR", 30, ownerUnlocked,
                            ownerUnlocked
                                    ? "All EVE Premium features are unlocked for your Owner/Admin account."
                                    : "Sign in with EVE Cloud Account to view your plan & entitlement.",
                            Collections.singletonList("Unlimited eligible mock test reattempts"),
                            false, false, 10, "play_billing", Collections.emptyList(), PremiumGates.defaults()),
                    resolveEffectiveEntitlement(
                            new EntitlementStatus(false, "SIGNED_OUT", "", 0L, null, false, ""),
                            ownerUnlocked)
            );
            if (hasPrivateIdentity) {
                postIfCurrent(captured, callback, snap, null);
            } else {
                post(callback, snap, null);
            }
        });
    }

    public void createOrder(String paymentMethod, Callback<PaymentOrder> callback) {
        final PremiumIdentity captured = captureCurrentIdentity();
        if (!captured.isValidForPrivateData()) {
            post(callback, null, "Sign in to start checkout.");
            return;
        }
        createOrderInternal(captured, paymentMethod, true, callback);
    }

    private void createOrderInternal(
            @NonNull PremiumIdentity captured,
            String paymentMethod,
            boolean allowRetryOn401,
            Callback<PaymentOrder> callback) {
        if (!isIdentityCurrent(captured)) {
            return;
        }
        tokenProvider.ensureToken(captured.account, !allowRetryOn401, (token, errorMessage) -> {
            if (!isIdentityCurrent(captured)) {
                return;
            }
            if (token == null || token.trim().isEmpty()) {
                postIfCurrent(captured, callback, null, errorMessage != null && !errorMessage.isEmpty()
                        ? errorMessage
                        : "Authentication token unavailable.");
                return;
            }
            executor.execute(() -> {
                if (!isIdentityCurrent(captured)) {
                    return;
                }
                try {
                    JSONObject body = new JSONObject();
                    body.put("paymentMethod", paymentMethod);
                    JSONObject root = networkPort.postJsonRoot("/api/premium/orders/create", token, body);
                    if (!isIdentityCurrent(captured)) {
                        return;
                    }
                    JSONObject d = root.optJSONObject("data");
                    if (d == null) {
                        postIfCurrent(captured, callback, null, "Invalid payment order response.");
                        return;
                    }
                    postIfCurrent(captured, callback, new PaymentOrder(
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
                    if (be.unauthorized && allowRetryOn401 && isIdentityCurrent(captured)) {
                        createOrderInternal(captured, paymentMethod, false, callback);
                        return;
                    }
                    postIfCurrent(captured, callback, null, be.getMessage() != null ? be.getMessage() : "Unable to create payment order.");
                } catch (Throwable t) {
                    postIfCurrent(captured, callback, null, t.getMessage() != null ? t.getMessage() : "Unable to create payment order.");
                }
            });
        });
    }

    public void checkOrderStatus(String orderId, Callback<OrderStatusResult> callback) {
        final PremiumIdentity captured = captureCurrentIdentity();
        if (!captured.isValidForPrivateData()) {
            post(callback, null, "Sign in to check payment status.");
            return;
        }
        tokenProvider.ensureToken(captured.account, false, (token, errorMessage) -> {
            if (!isIdentityCurrent(captured)) {
                return;
            }
            if (token == null || token.trim().isEmpty()) {
                postIfCurrent(captured, callback, null, errorMessage != null && !errorMessage.isEmpty()
                        ? errorMessage
                        : "Authentication token unavailable.");
                return;
            }
            executor.execute(() -> {
                if (!isIdentityCurrent(captured)) {
                    return;
                }
                try {
                    JSONObject root = networkPort.getJsonRoot("/api/premium/orders/" + orderId + "/status", token);
                    if (!isIdentityCurrent(captured)) {
                        return;
                    }
                    JSONObject d = root.optJSONObject("data");
                    if (d == null) {
                        postIfCurrent(captured, callback, null, "Order status unavailable.");
                        return;
                    }
                    postIfCurrent(captured, callback, new OrderStatusResult(
                            d.optString("orderId", orderId),
                            d.optString("status", "CREATED"),
                            d.optBoolean("isPremium", false)
                    ), null);
                } catch (Throwable t) {
                    postIfCurrent(captured, callback, null, t.getMessage() != null ? t.getMessage() : "Unable to check payment status.");
                }
            });
        });
    }

    private static PlanDetails defaultPlan() {
        return new PlanDetails(false, "default", "EVE Premium", 99, "INR", 30, false, "",
                Collections.emptyList(), false, false, 10, "play_billing", Collections.emptyList(), PremiumGates.defaults());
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
            mainPoster.post(() -> callback.onResult(data, error));
        }
    }

    private <T> void postIfCurrent(@NonNull PremiumIdentity captured, Callback<T> callback, T data, String error) {
        if (callback != null) {
            mainPoster.post(() -> {
                if (isIdentityCurrent(captured)) {
                    callback.onResult(data, error);
                }
            });
        }
    }
}
