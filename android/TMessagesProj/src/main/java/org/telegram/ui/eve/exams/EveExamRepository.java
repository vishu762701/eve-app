package org.telegram.ui.eve.exams;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;


import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveErrorReporter;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.polls.EvePollModel;
import org.telegram.ui.eve.storage.EveStorage;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Authoritative repository loading available exams, published tests,
 * live test sessions, server grading, history, leaderboards, and broadcasts
 * from the EVE Cloudflare Worker + D1 backend.
 */
public final class EveExamRepository {

    public interface CatalogListener {
        void onExamCatalogUpdated(EveExamModels.ExamCatalogResult result);
    }

    public interface ExamTestsCallback {
        void onLoaded(List<EveExamModels.GeneratedTestSummary> tests, String errorMessage);
    }

    public interface ApiCallback<T> {
        void onComplete(T data, String errorMessage);
    }

    private interface TokenTask {
        void execute(String token) throws Exception;
    }

    private static volatile EveExamRepository instance;

    private static final String PREFS_DRAFTS = "eve_test_drafts";
    private static final String DRAFT_OWNER_PREFIX = "draft_u_";
    private static final String DRAFT_LEGACY_PREFIX = "draft_";
    public static final int MAX_SUBMIT_RETRY_ATTEMPTS = 8;
    public static final int MAX_FLUSH_BATCH_SIZE = 5;

    public interface OwnerUidProvider {
        @NonNull String resolveOwnerUid(int account);
    }

    public interface AccountGenerationProvider {
        long resolveGeneration(int account);
    }

    public interface AccountStorageProvider {
        @Nullable EveStorage resolveStorage(int account);
    }

    public enum RecoveryStatus {
        COMPLETED,
        PENDING_STILL_PRESENT,
        AUTH_REQUIRED,
        REJECTED,
        STORAGE_ERROR,
        NOT_FOUND,
        ACCOUNT_CHANGED
    }

    public static final class RecoveryOutcome {
        @NonNull public final RecoveryStatus status;
        @Nullable public final EveExamModels.AttemptResult result;
        @Nullable public final EveExamModels.PendingSubmitRecord record;
        @NonNull public final String message;
        public final int httpStatus;

        public RecoveryOutcome(
                @NonNull RecoveryStatus status,
                @Nullable EveExamModels.AttemptResult result,
                @Nullable EveExamModels.PendingSubmitRecord record,
                @Nullable String message,
                int httpStatus) {
            this.status = status;
            this.result = result;
            this.record = record;
            this.message = message != null ? message.trim() : "";
            this.httpStatus = Math.max(0, httpStatus);
        }

        public boolean isCompleted() {
            return status == RecoveryStatus.COMPLETED && result != null;
        }
    }

    public static final class SubmitOutcome {
        @NonNull public final EveExamModels.PendingSubmitState state;
        @Nullable public final EveExamModels.AttemptResult result;
        @NonNull public final String errorMessage;
        public final boolean savedLocally;
        public final long retryAfterMs;
        public final int httpStatus;
        @NonNull public final String clientAttemptId;

        public SubmitOutcome(
                @NonNull EveExamModels.PendingSubmitState state,
                @Nullable EveExamModels.AttemptResult result,
                @Nullable String errorMessage,
                boolean savedLocally,
                long retryAfterMs,
                int httpStatus,
                @Nullable String clientAttemptId) {
            this.state = state;
            this.result = result;
            this.errorMessage = errorMessage != null ? errorMessage.trim() : "";
            this.savedLocally = savedLocally;
            this.retryAfterMs = Math.max(0L, retryAfterMs);
            this.httpStatus = Math.max(0, httpStatus);
            this.clientAttemptId = clientAttemptId != null ? clientAttemptId.trim() : "";
        }

        public boolean isCompleted() {
            return state == EveExamModels.PendingSubmitState.COMPLETED && result != null;
        }
    }

    @NonNull
    public static String buildDraftPrefsKey(@Nullable String ownerUid, @Nullable String attemptKey) {
        String cleanAttempt = attemptKey != null ? attemptKey.trim() : "";
        if (cleanAttempt.isEmpty()) {
            return "";
        }
        String token = EveStorage.buildOwnerScopeToken(ownerUid);
        if (token.isEmpty()) {
            return "";
        }
        return DRAFT_OWNER_PREFIX + token + "__" + cleanAttempt;
    }

    @NonNull
    private static String buildDraftOwnerPrefix(@Nullable String ownerUid) {
        String token = EveStorage.buildOwnerScopeToken(ownerUid);
        if (token.isEmpty()) {
            return "";
        }
        return DRAFT_OWNER_PREFIX + token + "__";
    }

    public static long computeRetryBackoffMs(int retryCount, long serverRetryAfterMs) {
        int clampedAttempt = Math.max(1, Math.min(MAX_SUBMIT_RETRY_ATTEMPTS, retryCount));
        long expMs = 5_000L * (1L << Math.min(9, clampedAttempt - 1));
        long capped = Math.min(30 * 60_000L, expMs);
        return Math.max(capped, Math.max(0L, Math.min(3_600_000L, serverRetryAfterMs)));
    }

    public static final class AnnouncementChannelSummary {
        public final String channelName;
        public final String channelAvatarUrl;
        public final String channelAvatarEmoji;
        public final String latestPreview;
        public final int latestTimestampSec;
        public final long latestTimestampMs;
        public final int unreadCount;

        public AnnouncementChannelSummary(
                String channelName,
                String channelAvatarUrl,
                String latestPreview,
                int latestTimestampSec,
                long latestTimestampMs,
                int unreadCount) {
            this(channelName, channelAvatarUrl, latestPreview, latestTimestampSec, latestTimestampMs, unreadCount, "");
        }

        public AnnouncementChannelSummary(
                String channelName,
                String channelAvatarUrl,
                String latestPreview,
                int latestTimestampSec,
                long latestTimestampMs,
                int unreadCount,
                String channelAvatarEmoji) {
            this.channelName = channelName != null && !channelName.trim().isEmpty() ? channelName.trim() : "Announcements";
            this.channelAvatarUrl = channelAvatarUrl != null ? channelAvatarUrl.trim() : "";
            this.channelAvatarEmoji = channelAvatarEmoji != null ? channelAvatarEmoji.trim() : "";
            this.latestPreview = latestPreview != null ? latestPreview : "";
            this.latestTimestampSec = Math.max(0, latestTimestampSec);
            this.latestTimestampMs = Math.max(0L, latestTimestampMs);
            this.unreadCount = Math.max(0, unreadCount);
        }
    }

    static final long STARTUP_FRESHNESS_TTL_MS = 25_000L;

    interface AsyncTokenProvider {
        void resolveToken(ApiCallback<String> callback);
    }

    interface BackendGateway {
        EveBackendClient.AppConfigResult fetchPublicAppConfig() throws EveBackendClient.BackendException;
        JSONObject getPublicJsonRoot(String path) throws EveBackendClient.BackendException;
        JSONObject getJsonRoot(String path, String firebaseIdToken) throws EveBackendClient.BackendException;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(6);
    private final ExecutorService fanoutExecutor = Executors.newFixedThreadPool(4);
    private final ExecutorService legacyVoteExecutor = Executors.newFixedThreadPool(2);
    private final CopyOnWriteArrayList<CatalogListener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, EveExamModels.AttemptResult> recentSubmittedAttempts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, EveExamModels.AttemptSessionSummary> recentActiveSessions = new ConcurrentHashMap<>();
    private final Set<String> recentlyClearedSessions = ConcurrentHashMap.newKeySet();
    private final Set<String> inFlightSubmitKeys = ConcurrentHashMap.newKeySet();
    private final Set<String> flushInFlightOwners = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean attemptHistoryHydrating = new AtomicBoolean(false);
    @Nullable
    private volatile Set<String> cachedOfflineTestKeys;
    private volatile int cachedOfflineTestAccount = -1;
    private final java.util.concurrent.atomic.AtomicLong sessionsGeneration = new java.util.concurrent.atomic.AtomicLong(0L);
    private volatile boolean hasAuthoritativeServerSessions = false;
    private final AtomicBoolean loading = new AtomicBoolean(false);
    private final AtomicBoolean pendingForceRefresh = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, Object> parsedMemoryCache = new ConcurrentHashMap<>();
    private final EveBackendClient backendClient;
    private final BackendGateway backendGateway;
    private final AsyncTokenProvider asyncTokenProvider;
    private final boolean hasCustomTokenProvider;
    @Nullable
    private final EveStorage overrideStorage;
    @Nullable
    private volatile OwnerUidProvider overrideOwnerUidProvider;
    private volatile AccountGenerationProvider overrideAccountGenerationProvider;
    private volatile AccountStorageProvider overrideAccountStorageProvider;

    private final Object appConfigLock = new Object();
    private final Object hydrationLock = new Object();
    private boolean appConfigInFlight = false;
    private final List<ApiCallback<EveBackendClient.AppConfigResult>> appConfigWaiters = new ArrayList<>();
    private final List<ApiCallback<EveBackendClient.AppConfigResult>> appConfigWorkerWaiters = new ArrayList<>();

    private final Object bannersLock = new Object();
    private boolean bannersInFlight = false;
    private final List<ApiCallback<List<EveAdminModels.BannerItem>>> bannersWaiters = new ArrayList<>();

    private final Object channelSummaryLock = new Object();
    private boolean channelSummaryInFlight = false;
    private final List<ApiCallback<AnnouncementChannelSummary>> channelSummaryWaiters = new ArrayList<>();

    private volatile EveExamModels.ExamCatalogResult currentResult =
            new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADING, Collections.emptyList(), "");
    private volatile List<EveExamModels.ExamSummary> allExamSummaries = Collections.emptyList();
    private volatile List<EveAdminModels.BannerItem> cachedBanners = Collections.emptyList();
    private volatile EveBackendClient.AppConfigResult cachedAppConfig;
    private volatile List<EveExamModels.BroadcastItem> cachedBroadcasts = Collections.emptyList();
    private volatile List<EvePollModel> cachedActivePolls = Collections.emptyList();
    private volatile List<EveExamModels.BookmarkedQuestion> cachedBookmarks = Collections.emptyList();
    private volatile AnnouncementChannelSummary cachedChannelSummary;
    private volatile Set<String> pinnedExamIds = Collections.emptySet();
    private volatile long lastSuccessLoadMs;
    private volatile boolean activeLoadForceRefresh;
    private volatile long lastAppConfigSuccessMs;
    private volatile long lastBannersSuccessMs;
    private volatile long lastChannelSummarySuccessMs;
    private volatile long lastSeenAnnouncementMsCache = -1L;
    private volatile boolean diskHydrated = false;
    private volatile boolean catalogHydrated = false;
    private volatile JSONArray cachedTestsJson;

    private volatile String preferredTestLanguageCache;
    private final java.util.Map<String, String> attemptLanguageOverrides = new java.util.concurrent.ConcurrentHashMap<>();

    public void setAttemptLanguage(@Nullable String attemptKey, @Nullable String lang) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        String normalized = "english".equalsIgnoreCase(lang) ? "english" : "hindi";
        attemptLanguageOverrides.put(cleanKey, normalized);
        try {
            storage().saveKvCache(EveStorage.KV_ATTEMPT_LANG_PREFIX + cleanKey, normalized, true);
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    public String getAttemptLanguage(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return null;
        }
        String cleanKey = attemptKey.trim();
        String cached = attemptLanguageOverrides.get(cleanKey);
        if ("hindi".equals(cached) || "english".equals(cached)) {
            return cached;
        }
        try {
            String saved = storage().loadKvCache(EveStorage.KV_ATTEMPT_LANG_PREFIX + cleanKey);
            if ("hindi".equalsIgnoreCase(saved) || "english".equalsIgnoreCase(saved)) {
                String norm = saved.toLowerCase(java.util.Locale.US);
                attemptLanguageOverrides.put(cleanKey, norm);
                return norm;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public void clearAttemptLanguage(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        attemptLanguageOverrides.remove(cleanKey);
        try {
            storage().deleteKvCache(EveStorage.KV_ATTEMPT_LANG_PREFIX + cleanKey);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Resolves initial display language for an exam attempt:
     * Hindi-only exams -> "hindi"; explicit per-attempt choice -> that choice;
     * Bilingual (or unset) exams -> "hindi" default with 1-tap English toggle;
     * English-only exams -> "english".
     */
    public String resolveInitialLanguageForExam(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable String attemptKey) {
        if (exam != null && exam.isHindiOnly()) {
            return "hindi";
        }
        String explicitForAttempt = getAttemptLanguage(attemptKey);
        if (explicitForAttempt != null) {
            return explicitForAttempt;
        }
        if (exam == null || exam.isBilingual()) {
            return "hindi";
        }
        return "english";
    }

    public String getPreferredTestLanguage() {
        String cached = preferredTestLanguageCache;
        if ("hindi".equals(cached) || "english".equals(cached)) {
            return cached;
        }
        try {
            String saved = storage().loadKvCache(EveStorage.KV_PREFERRED_TEST_LANG);
            if ("hindi".equalsIgnoreCase(saved) || "english".equalsIgnoreCase(saved)) {
                preferredTestLanguageCache = saved.toLowerCase(java.util.Locale.US);
                return preferredTestLanguageCache;
            }
        } catch (Throwable ignored) {
        }
        boolean defaultHindi = false;
        try {
            defaultHindi = org.telegram.messenger.LocaleController.isHindiSelected();
        } catch (Throwable ignored) {
        }
        preferredTestLanguageCache = defaultHindi ? "hindi" : "english";
        return preferredTestLanguageCache;
    }

    public void setPreferredTestLanguage(String lang) {
        String normalized = "hindi".equalsIgnoreCase(lang) ? "hindi" : "english";
        preferredTestLanguageCache = normalized;
        try {
            storage().saveKvCache(EveStorage.KV_PREFERRED_TEST_LANG, normalized, false);
        } catch (Throwable ignored) {
        }
    }

    public boolean isHindiPreferred() {
        return "hindi".equals(getPreferredTestLanguage());
    }

    private EveExamRepository() {
        this(new EveBackendClient(), null, true, null, null);
        EveBackendClient.setMaintenanceSignalObserver(this::applyMaintenanceSignal);
    }

    EveExamRepository(
            @NonNull EveBackendClient customBackendClient,
            @Nullable BackendGateway customGateway,
            boolean autoHydrate,
            @Nullable AsyncTokenProvider customTokenProvider) {
        this(customBackendClient, customGateway, autoHydrate, customTokenProvider, null);
    }

    EveExamRepository(
            @NonNull EveBackendClient customBackendClient,
            @Nullable BackendGateway customGateway,
            boolean autoHydrate,
            @Nullable AsyncTokenProvider customTokenProvider,
            @Nullable EveStorage customStorage) {
        this.backendClient = customBackendClient;
        this.overrideStorage = customStorage;
        this.backendGateway = customGateway != null ? customGateway : new BackendGateway() {
            @Override
            public EveBackendClient.AppConfigResult fetchPublicAppConfig() throws EveBackendClient.BackendException {
                return backendClient.fetchPublicAppConfig();
            }

            @Override
            public JSONObject getPublicJsonRoot(String path) throws EveBackendClient.BackendException {
                return backendClient.getPublicJsonRoot(path);
            }

            @Override
            public JSONObject getJsonRoot(String path, String firebaseIdToken) throws EveBackendClient.BackendException {
                return backendClient.getJsonRoot(path, firebaseIdToken);
            }
        };
        this.asyncTokenProvider = customTokenProvider != null ? customTokenProvider : this::resolveFirebaseTokenAsync;
        this.hasCustomTokenProvider = customTokenProvider != null;
        if (autoHydrate) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ioExecutor.execute(() -> {
                    hydrateFromDiskCache();
                    EveExamModels.ExamCatalogResult hydrated = currentResult;
                    if (hydrated != null && hydrated.state == EveExamModels.LoadState.LOADED) {
                        notifyListeners(hydrated);
                    }
                });
            } else {
                hydrateFromDiskCache();
            }
        }
    }

    public static void setInstanceForTest(@Nullable EveExamRepository testInstance) {
        instance = testInstance;
    }

    private EveStorage storage() {
        return storageForAccount(UserConfig.selectedAccount);
    }

    private EveStorage storageForAccount(int account) {
        AccountStorageProvider provider = overrideAccountStorageProvider;
        if (provider != null) {
            EveStorage resolved = provider.resolveStorage(account);
            if (resolved != null) {
                return resolved;
            }
        }
        return overrideStorage != null ? overrideStorage : EveStorage.getInstance(account);
    }

    public void setAccountStorageProviderForTest(@Nullable AccountStorageProvider provider) {
        this.overrideAccountStorageProvider = provider;
    }

    void setOwnerUidProviderForTest(@Nullable OwnerUidProvider provider) {
        this.overrideOwnerUidProvider = provider;
    }

    void setAccountGenerationProviderForTest(@Nullable AccountGenerationProvider provider) {
        this.overrideAccountGenerationProvider = provider;
    }

    public long resolveAccountGeneration(int account) {
        AccountGenerationProvider provider = overrideAccountGenerationProvider;
        if (provider != null) {
            return provider.resolveGeneration(account);
        }
        try {
            return EveAuthManager.getInstance().getAccountGeneration(account);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    @NonNull
    public String resolveOwnerUidForAccount(int account) {
        OwnerUidProvider provider = overrideOwnerUidProvider;
        if (provider != null) {
            String custom = provider.resolveOwnerUid(account);
            return custom != null ? custom.trim() : "";
        }
        try {
            return EveAuthManager.getInstance().getUidForAccountSync(account);
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    public String getCurrentOwnerUid() {
        return resolveOwnerUidForAccount(UserConfig.selectedAccount);
    }

    void expireStartupTtlsForTest() {
        long stale = System.currentTimeMillis() - STARTUP_FRESHNESS_TTL_MS - 1_000L;
        lastAppConfigSuccessMs = stale;
        lastBannersSuccessMs = stale;
        lastChannelSummarySuccessMs = stale;
    }

    private void resolveFirebaseTokenAsync(ApiCallback<String> callback) {
        fanoutExecutor.execute(() -> {
            try {
                EveAuthManager authManager = EveAuthManager.getInstance();
                authManager.ensureStudentToken(org.telegram.messenger.UserConfig.selectedAccount, false, (token, errorMessage) -> {
                    if (callback != null) {
                        callback.onComplete(token, errorMessage != null ? errorMessage : "");
                    }
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveExamRepository", "resolveFirebaseTokenAsync failed", t);
                if (callback != null) {
                    callback.onComplete(null, "");
                }
            }
        });
    }

    private static boolean isMainThread() {
        try {
            Looper looper = Looper.myLooper();
            return looper != null && looper == Looper.getMainLooper();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void runOnBackgroundQueue(Runnable task) {
        if (task == null) return;
        try {
            if (org.telegram.messenger.Utilities.globalQueue != null) {
                org.telegram.messenger.Utilities.globalQueue.postRunnable(task);
                return;
            }
        } catch (Throwable ignored) {
        }
        ioExecutor.execute(task);
    }

    public void invalidateMemoryCachesOnAdminMutation(boolean configMutated) {
        lastSuccessLoadMs = 0L;
        if (configMutated) {
            parsedMemoryCache.remove("app_config");
            cachedAppConfig = null;
            cachedChannelSummary = null;
            lastAppConfigSuccessMs = 0L;
            lastChannelSummarySuccessMs = 0L;
            try {
                storage().deleteKvCache(EveStorage.KV_APP_CONFIG);
                storage().clearSyncVersion();
            } catch (Throwable t) {
                EveErrorReporter.report("EveExamRepository", "invalidateMemoryCachesOnAdminMutation config clear failed", t);
            }
        } else {
            for (String key : parsedMemoryCache.keySet()) {
                if (key.startsWith("exam_tests_")) {
                    parsedMemoryCache.remove(key);
                }
            }
            try {
                storage().clearSyncVersion();
            } catch (Throwable t) {
                EveErrorReporter.report("EveExamRepository", "invalidateMemoryCachesOnAdminMutation clearSyncVersion failed", t);
            }
            if (!listeners.isEmpty()) {
                mainHandler.post(() -> loadExams(true));
            }
        }
    }

    public void invalidateContentCachesOnAdminMutation() {
        parsedMemoryCache.remove("broadcasts_all");
        cachedBanners = Collections.emptyList();
        cachedBroadcasts = Collections.emptyList();
        cachedActivePolls = Collections.emptyList();
        cachedChannelSummary = null;
        lastBannersSuccessMs = 0L;
        lastChannelSummarySuccessMs = 0L;
        try {
            EveStorage db = storage();
            db.clearBanners();
            db.clearBroadcasts();
            db.clearPolls();
            db.clearSyncVersion();
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "invalidateContentCachesOnAdminMutation failed", t);
        }
    }

    /**
     * Switches user-scoped state cleanly when switching Telegram accounts without wiping
     * shared public metadata (app_config, announcement channel avatar/name, banners) or
     * dropping visible exam cards into an empty flicker state.
     */
    public void onAccountChanged() {
        recentSubmittedAttempts.clear();
        recentActiveSessions.clear();
        recentlyClearedSessions.clear();
        hasAuthoritativeServerSessions = false;
        sessionsGeneration.incrementAndGet();
        pinnedExamIds = Collections.emptySet();
        cachedActivePolls = Collections.emptyList();
        cachedBookmarks = Collections.emptyList();
        lastSuccessLoadMs = 0L;
        lastChannelSummarySuccessMs = 0L;
        for (String key : parsedMemoryCache.keySet()) {
            if (!"app_config".equals(key) && !"broadcasts_all".equals(key)) {
                parsedMemoryCache.remove(key);
            }
        }
        try {
            storage().clearUserData();
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "onAccountChanged storage clearUserData failed", t);
        }
        List<EveExamModels.ExamSummary> currentExams = currentResult != null ? currentResult.exams : Collections.emptyList();
        if (currentExams != null && !currentExams.isEmpty()) {
            List<EveExamModels.ExamSummary> unpinned = new ArrayList<>(currentExams.size());
            for (EveExamModels.ExamSummary exam : currentExams) {
                if (exam != null) {
                    unpinned.add(exam.withPinned(false));
                }
            }
            currentResult = new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADED, Collections.unmodifiableList(unpinned), "");
            notifyListeners(currentResult);
        }
    }

    public void clearCacheOnSignOut() {
        clearCacheOnSignOut(true);
    }

    /**
     * Removes only the proven deleted owner's pending submissions and drafts strictly from
     * {@code originatingAccount}'s database (never inferring target from mutable {@code UserConfig.selectedAccount}).
     * Clears active in-memory/user-scoped exam caches only when {@code clearActiveSessionCaches}
     * is true so a concurrent switch to another account is never disrupted.
     * Must be invoked off the main thread.
     */
    @NonNull
    public EveStorage.PendingClearResult clearDeletedOwnerExamData(
            int originatingAccount,
            @Nullable String ownerUid,
            boolean clearActiveSessionCaches) {
        if (originatingAccount < 0) {
            return new EveStorage.PendingClearResult(false, 0, new IllegalArgumentException("originatingAccount must be >= 0"));
        }
        if (ownerUid == null || ownerUid.trim().isEmpty()) {
            return new EveStorage.PendingClearResult(false, 0, new IllegalArgumentException("ownerUid is required"));
        }
        String cleanOwner = ownerUid.trim();
        EveStorage targetStorage;
        try {
            AccountStorageProvider provider = overrideAccountStorageProvider;
            targetStorage = provider != null ? provider.resolveStorage(originatingAccount) : storageForAccount(originatingAccount);
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "clearDeletedOwnerExamData storage resolution failed", t);
            return new EveStorage.PendingClearResult(false, 0, t);
        }
        if (targetStorage == null) {
            return new EveStorage.PendingClearResult(
                    false,
                    0,
                    new IllegalStateException("Originating EveStorage is unavailable for account " + originatingAccount));
        }
        EveStorage.PendingClearResult pendingRes;
        try {
            pendingRes = targetStorage.clearPendingSubmitsForOwnerChecked(cleanOwner);
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "clearDeletedOwnerExamData pending cleanup failed", t);
            pendingRes = new EveStorage.PendingClearResult(false, 0, t);
        }
        boolean draftsOk = clearDraftsForOwner(cleanOwner);
        boolean activeCacheOk = true;
        if (clearActiveSessionCaches) {
            activeCacheOk = clearCacheOnSignOutForStorage(targetStorage, true);
        }
        if (!pendingRes.ok) {
            return pendingRes;
        }
        if (!draftsOk) {
            return new EveStorage.PendingClearResult(
                    false,
                    pendingRes.deletedCount,
                    new IllegalStateException("Failed to clear deleted owner exam drafts"));
        }
        if (!activeCacheOk) {
            return new EveStorage.PendingClearResult(
                    false,
                    pendingRes.deletedCount,
                    new IllegalStateException("Failed to clear deleted owner user-scoped exam cache"));
        }
        return pendingRes;
    }

    public boolean clearDraftsForOwner(@Nullable String ownerUid) {
        String prefix = buildDraftOwnerPrefix(ownerUid);
        if (prefix.isEmpty()) {
            return false;
        }
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null) {
            return false;
        }
        try {
            SharedPreferences prefs = appContext.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE);
            Map<String, ?> all = prefs.getAll();
            if (all == null || all.isEmpty()) {
                return true;
            }
            SharedPreferences.Editor editor = prefs.edit();
            boolean changed = false;
            for (String key : all.keySet()) {
                if (key != null && key.startsWith(prefix)) {
                    editor.remove(key);
                    changed = true;
                }
            }
            return !changed || editor.commit();
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "clearDraftsForOwner failed", t);
            return false;
        }
    }

    public void clearCacheOnSignOut(boolean preservePendingSubmits) {
        clearCacheOnSignOutForStorage(storageForAccount(UserConfig.selectedAccount), preservePendingSubmits);
    }

    private boolean clearCacheOnSignOutForStorage(@Nullable EveStorage db, boolean preservePendingSubmits) {
        for (String key : parsedMemoryCache.keySet()) {
            if (!"app_config".equals(key) && !"broadcasts_all".equals(key)) {
                parsedMemoryCache.remove(key);
            }
        }
        recentSubmittedAttempts.clear();
        recentActiveSessions.clear();
        recentlyClearedSessions.clear();
        hasAuthoritativeServerSessions = false;
        sessionsGeneration.incrementAndGet();
        allExamSummaries = Collections.emptyList();
        pinnedExamIds = Collections.emptySet();
        cachedActivePolls = Collections.emptyList();
        cachedBookmarks = Collections.emptyList();
        cachedOfflineTestKeys = null;
        cachedOfflineTestAccount = -1;
        lastSuccessLoadMs = 0L;
        lastChannelSummarySuccessMs = 0L;
        lastSeenAnnouncementMsCache = 0L;
        diskHydrated = false;
        catalogHydrated = false;
        cachedTestsJson = null;
        currentResult = new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADING, Collections.emptyList(), "");
        if (db == null) {
            return false;
        }
        try {
            if (preservePendingSubmits) {
                return db.clearUserDataChecked();
            } else {
                db.clearAll();
                return true;
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "invalidateAllCaches clear failed", t);
            return false;
        }
    }

    public boolean isDiskHydrated() {
        return diskHydrated;
    }

    public void ensureCatalogHydratedSync() {
        if (catalogHydrated) {
            return;
        }
        synchronized (hydrationLock) {
            if (!catalogHydrated) {
                try {
                    EveStorage db = storage();
                    hydrateExamCatalogFromDisk();
                    hydrateBannersFromDb(db);
                    hydrateChannelSummaryFromDb(db);
                    warmCachedStickerPacks(UserConfig.selectedAccount);
                } finally {
                    catalogHydrated = true;
                }
            }
        }
    }

    private static void warmCachedStickerPacks(int account) {
        try {
            if (!org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.isMtprotoAvailable()) {
                return;
            }
            org.telegram.messenger.MediaDataController mdc =
                    org.telegram.messenger.MediaDataController.getInstance(account);
            if (mdc != null) {
                mdc.checkStickers(org.telegram.messenger.MediaDataController.TYPE_IMAGE);
                mdc.checkStickers(org.telegram.messenger.MediaDataController.TYPE_EMOJI);
            }
        } catch (Throwable ignored) {
        }
    }

    private void hydrateBannersFromDb(EveStorage db) {
        try {
            JSONArray bannersArr = db.loadBannersJson();
            if (bannersArr.length() > 0) {
                List<EveAdminModels.BannerItem> bList = EveAdminModels.BannerItem.parseList(bannersArr);
                List<EveAdminModels.BannerItem> activeBanners = new ArrayList<>();
                for (EveAdminModels.BannerItem b : bList) {
                    if (b != null && b.active) activeBanners.add(b);
                }
                if (!activeBanners.isEmpty()) {
                    cachedBanners = Collections.unmodifiableList(activeBanners);
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "hydrateBannersFromDb failed", t);
        }
    }

    private void hydrateChannelSummaryFromDb(EveStorage db) {
        try {
            String cfgRaw = db.loadKvCache(EveStorage.KV_APP_CONFIG);
            if (!cfgRaw.isEmpty()) {
                cachedAppConfig = EveBackendClient.AppConfigResult.fromJson(new JSONObject(cfgRaw));
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "hydrateChannelSummaryFromDb appConfig failed", t);
        }
        long lastSeenMs = 0L;
        try {
            lastSeenMs = getLastSeenAnnouncementMs();
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "hydrateChannelSummaryFromDb lastSeen failed", t);
        }
        try {
            List<EveExamModels.BroadcastItem> bcs = getCachedBroadcasts();
            if (!bcs.isEmpty()) {
                cachedBroadcasts = Collections.unmodifiableList(bcs);
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "hydrateChannelSummaryFromDb broadcasts failed", t);
        }
        try {
            List<EvePollModel> polls = getCachedActivePolls();
            if (!polls.isEmpty()) {
                cachedActivePolls = Collections.unmodifiableList(polls);
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "hydrateChannelSummaryFromDb polls failed", t);
        }
        if (cachedAppConfig != null || !cachedBroadcasts.isEmpty() || !cachedActivePolls.isEmpty()) {
            cachedChannelSummary = buildChannelSummary(cachedAppConfig, cachedBroadcasts, cachedActivePolls, lastSeenMs);
        }
    }

    void hydrateFromDiskCache() {
        synchronized (hydrationLock) {
            if (diskHydrated) {
                return;
            }
            long hydrateStartMs = android.os.SystemClock.elapsedRealtime();
            final EveStorage db = storage();
            Future<?> bannersFuture = fanoutExecutor.submit(() -> hydrateBannersFromDb(db));
            Future<?> summaryDepsFuture = fanoutExecutor.submit(() -> {
                hydrateChannelSummaryFromDb(db);
                try {
                    List<EveExamModels.BookmarkedQuestion> bms = parseBookmarkedQuestions(db.loadBookmarksJson());
                    if (!bms.isEmpty()) {
                        cachedBookmarks = Collections.unmodifiableList(bms);
                    }
                } catch (Throwable t) {
                    EveErrorReporter.report("EveExamRepository", "hydrateFromDiskCache bookmarks failed", t);
                }
            });
            hydrateExamCatalogFromDisk();
            hydrateAttemptHistoryFromDisk();
            hydrateAttemptSessionsFromDisk();
            try {
                bannersFuture.get();
            } catch (Throwable ignored) {
            }
            try {
                summaryDepsFuture.get();
            } catch (Throwable ignored) {
            }
            catalogHydrated = true;
            diskHydrated = true;
            long launchStart = EveAuthManager.getInstance().getLaunchCreateStartElapsedMs();
            if (launchStart > 0L) {
                long nowElapsed = android.os.SystemClock.elapsedRealtime();
                long sinceLaunch = Math.max(0L, nowElapsed - launchStart);
                FileLog.d("[EVE_STARTUP] repo_disk_hydrated_ms=" + sinceLaunch
                        + " duration_ms=" + Math.max(0L, nowElapsed - hydrateStartMs));
            }
        }
    }

    private void hydrateExamCatalogFromDisk() {
        try {
            EveStorage db = storage();
            Set<String> pins = db.loadPinnedExamIds();
            if (pins != null) {
                pinnedExamIds = Collections.unmodifiableSet(pins);
            }
            JSONArray examsArr = db.loadExamsJson();
            JSONArray testsArr = db.loadTestsJson();
            cachedTestsJson = testsArr;
            if (examsArr.length() > 0) {
                List<EveExamModels.ExamSummary> parsed = parseExamCatalog(examsArr, testsArr, pinnedExamIds);
                allExamSummaries = parseAllExamsCatalog(examsArr, testsArr, pinnedExamIds);
                if (!parsed.isEmpty()) {
                    currentResult = new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADED, parsed, "");
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "hydrateExamCatalogFromDisk failed", t);
        }
    }

    public static EveExamRepository getInstance() {
        EveExamRepository local = instance;
        if (local == null) {
            synchronized (EveExamRepository.class) {
                local = instance;
                if (local == null) {
                    local = new EveExamRepository();
                    instance = local;
                }
            }
        }
        return local;
    }

    public EveExamModels.ExamCatalogResult getCurrentResult() {
        return currentResult;
    }

    public void addListener(CatalogListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(CatalogListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void loadExams(boolean forceRefresh) {
        ensureCatalogHydratedSync();
        if (!forceRefresh
                && currentResult.state == EveExamModels.LoadState.LOADED
                && (System.currentTimeMillis() - lastSuccessLoadMs) < 30_000L) {
            notifyListeners(currentResult);
            return;
        }
        if (!loading.compareAndSet(false, true)) {
            if (forceRefresh) {
                activeLoadForceRefresh = true;
                pendingForceRefresh.set(true);
            }
            return;
        }
        activeLoadForceRefresh = forceRefresh;
        if (currentResult.exams.isEmpty() && currentResult.state != EveExamModels.LoadState.LOADING) {
            publishResult(new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADING, currentResult.exams, ""));
        }

        ioExecutor.execute(() -> {
            if (!diskHydrated) {
                hydrateFromDiskCache();
                if (!currentResult.exams.isEmpty()) {
                    notifyListeners(currentResult);
                }
            }
            fetchCatalogWithActiveAccountToken(org.telegram.messenger.UserConfig.selectedAccount, false, true);
        });
    }

    private void fetchCatalogWithActiveAccountToken(int account, boolean forceRefreshToken, boolean allowRetryOn401) {
        ApiCallback<String> onToken = (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                completeCatalogLoading();
                String err = (errorMessage != null && !errorMessage.trim().isEmpty())
                        ? errorMessage
                        : "Could not verify EVE Cloud session.";
                if (!currentResult.exams.isEmpty()) {
                    // Keep cached exams visible on transient token fetch failure to prevent flicker.
                    publishResult(new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADED, currentResult.exams, ""));
                } else {
                    publishResult(new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.AUTH_REQUIRED, Collections.emptyList(), err));
                }
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    EveStorage db = storage();
                    JSONArray existingExams = db.loadExamsJson();
                    String sinceVersion = existingExams.length() > 0 ? db.getSyncVersion() : "";
                    String syncPath = sinceVersion.isEmpty()
                            ? "/api/sync"
                            : "/api/sync?sinceVersion=" + urlEncode(sinceVersion);

                    JSONObject syncRoot = backendGateway.getJsonRoot(syncPath, token);
                    if (syncRoot != null && syncRoot.optBoolean("unchanged", false)) {
                        JSONArray localTests = db.loadTestsJson();
                        Set<String> localPins = db.loadPinnedExamIds();
                        if (localPins != null) {
                            pinnedExamIds = Collections.unmodifiableSet(localPins);
                        }
                        cachedTestsJson = localTests;
                        allExamSummaries = parseAllExamsCatalog(existingExams, localTests, pinnedExamIds);
                        List<EveExamModels.ExamSummary> parsed = parseExamCatalog(existingExams, localTests, pinnedExamIds);
                        lastSuccessLoadMs = System.currentTimeMillis();
                        EveExamModels.LoadState state = parsed.isEmpty()
                                ? EveExamModels.LoadState.EMPTY
                                : EveExamModels.LoadState.LOADED;
                        EveExamModels.ExamCatalogResult prev = currentResult;
                        boolean isForce = activeLoadForceRefresh;
                        boolean sameLoadedCatalog = !isForce
                                && prev != null
                                && prev.state == EveExamModels.LoadState.LOADED
                                && state == EveExamModels.LoadState.LOADED
                                && EveExamDialogsMapper.hasSameExamAvatarsAndOrder(prev.exams, parsed);
                        completeCatalogLoading();
                        if (!sameLoadedCatalog) {
                            publishResult(new EveExamModels.ExamCatalogResult(state, parsed, ""));
                        }
                        return;
                    }

                    if (syncRoot != null && syncRoot.has("exams")) {
                        String nextVersion = cleanOptString(syncRoot, "version", "");
                        JSONArray examsJson = syncRoot.optJSONArray("exams");
                        JSONArray testsJson = syncRoot.optJSONArray("tests");
                        JSONArray pinsJson = syncRoot.optJSONArray("pinnedExamIds");
                        JSONArray attemptsJson = syncRoot.optJSONArray("attempts");
                        JSONArray sessionsJson = syncRoot.optJSONArray("sessions");
                        JSONArray broadcastsJson = syncRoot.optJSONArray("broadcasts");
                        JSONArray pollsJson = syncRoot.optJSONArray("polls");
                        JSONArray bannersJson = syncRoot.has("allBanners")
                                ? syncRoot.optJSONArray("allBanners")
                                : syncRoot.optJSONArray("banners");
                        JSONArray bookmarksJson = syncRoot.optJSONArray("bookmarks");
                        JSONObject appConfigJson = syncRoot.optJSONObject("appConfig");

                        long gen = sessionsGeneration.get();
                        db.applySyncSnapshot(
                                nextVersion, examsJson, testsJson, pinsJson, attemptsJson, sessionsJson,
                                broadcastsJson, pollsJson, bannersJson, bookmarksJson, appConfigJson);

                        if (pinsJson != null) {
                            pinnedExamIds = Collections.unmodifiableSet(parsePinnedIds(pinsJson));
                        }
                        if (testsJson != null) {
                            cachedTestsJson = testsJson;
                        }
                        if (attemptsJson != null) {
                            parsedMemoryCache.put("attempt_history", Collections.unmodifiableList(parseAttemptHistory(attemptsJson)));
                        }
                        if (sessionsJson != null && sessionsGeneration.get() == gen) {
                            Map<String, EveExamModels.AttemptSessionSummary> parsedSessions = parseAttemptSessions(sessionsJson);
                            parsedMemoryCache.put("attempt_sessions", Collections.unmodifiableMap(parsedSessions));
                            recentActiveSessions.clear();
                            recentlyClearedSessions.clear();
                            hasAuthoritativeServerSessions = true;
                            pruneStaleLocalDrafts(parsedSessions);
                        }
                        if (broadcastsJson != null) {
                            cachedBroadcasts = Collections.unmodifiableList(parseBroadcastsArray(broadcastsJson));
                        }
                        if (pollsJson != null) {
                            cachedActivePolls = Collections.unmodifiableList(parsePollsFromArray(pollsJson, token));
                        }
                        if (bannersJson != null) {
                            List<EveAdminModels.BannerItem> parsedBanners = EveAdminModels.BannerItem.parseList(bannersJson);
                            List<EveAdminModels.BannerItem> activeBanners = new ArrayList<>();
                            for (EveAdminModels.BannerItem b : parsedBanners) {
                                if (b != null && b.active) activeBanners.add(b);
                            }
                            cachedBanners = Collections.unmodifiableList(activeBanners);
                            lastBannersSuccessMs = System.currentTimeMillis();
                        }
                        if (bookmarksJson != null) {
                            cachedBookmarks = Collections.unmodifiableList(parseBookmarkedQuestions(bookmarksJson));
                        }
                        if (appConfigJson != null) {
                            cachedAppConfig = EveBackendClient.AppConfigResult.fromJson(appConfigJson);
                            lastAppConfigSuccessMs = System.currentTimeMillis();
                        }
                        if (cachedAppConfig != null || !cachedBroadcasts.isEmpty() || !cachedActivePolls.isEmpty()) {
                            cachedChannelSummary = buildChannelSummary(
                                    cachedAppConfig, cachedBroadcasts, cachedActivePolls, getLastSeenAnnouncementMs());
                            lastChannelSummarySuccessMs = System.currentTimeMillis();
                        }
                        for (String key : parsedMemoryCache.keySet()) {
                            if (key.startsWith("exam_tests_")) {
                                parsedMemoryCache.remove(key);
                            }
                        }
                        allExamSummaries = parseAllExamsCatalog(examsJson, testsJson, pinnedExamIds);
                        List<EveExamModels.ExamSummary> parsed = parseExamCatalog(examsJson, testsJson, pinnedExamIds);
                        lastSuccessLoadMs = System.currentTimeMillis();
                        EveExamModels.LoadState state = parsed.isEmpty()
                                ? EveExamModels.LoadState.EMPTY
                                : EveExamModels.LoadState.LOADED;
                        completeCatalogLoading();
                        publishResult(new EveExamModels.ExamCatalogResult(state, parsed, ""));
                        return;
                    }

                    fetchCatalogLegacyFallback(token);
                } catch (EveBackendClient.BackendException be) {
                    if (be.httpStatus == 404) {
                        try {
                            fetchCatalogLegacyFallback(token);
                            return;
                        } catch (EveBackendClient.BackendException legacyBe) {
                            be = legacyBe;
                        } catch (Throwable t) {
                            handleCatalogLoadThrowable(t);
                            return;
                        }
                    }
                    if (be.unauthorized && allowRetryOn401) {
                        fetchCatalogWithActiveAccountToken(account, true, false);
                        return;
                    }
                    completeCatalogLoading();
                    if (!currentResult.exams.isEmpty()) {
                        publishResult(new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADED, currentResult.exams, ""));
                    } else {
                        EveExamModels.LoadState errState = be.unauthorized
                                ? EveExamModels.LoadState.AUTH_REQUIRED
                                : EveExamModels.LoadState.ERROR;
                        publishResult(new EveExamModels.ExamCatalogResult(errState, Collections.emptyList(), be.getMessage()));
                    }
                } catch (Throwable t) {
                    handleCatalogLoadThrowable(t);
                }
            });
        };
        if (forceRefreshToken && !hasCustomTokenProvider) {
            EveAuthManager.getInstance().ensureStudentToken(account, true, (token, err) ->
                    onToken.onComplete(token, err != null ? err : ""));
        } else {
            asyncTokenProvider.resolveToken(onToken);
        }
    }

    private void fetchCatalogLegacyFallback(String token) throws Exception {
        Future<JSONArray> testsFuture = fanoutExecutor.submit(() -> {
            try {
                return backendClient.fetchGeneratedTestsJson(token, null);
            } catch (Exception e) {
                EveErrorReporter.report("EveExamRepository", "fetchGeneratedTestsJson failed", e);
                return null;
            }
        });
        Future<Set<String>> pinsFuture = fanoutExecutor.submit(() -> {
            try {
                return parsePinnedIds(backendClient.fetchPinnedExamIdsJson(token));
            } catch (Exception e) {
                EveErrorReporter.report("EveExamRepository", "fetchPinnedExamIdsJson failed", e);
                return null;
            }
        });
        JSONArray examsJson = backendClient.fetchExamsJson(token);
        if (!testsFuture.isDone() || !pinsFuture.isDone()) {
            JSONArray fallbackTests = testsFuture.isDone() ? testsFuture.get() : cachedTestsJson;
            Set<String> fallbackPins = pinsFuture.isDone() ? pinsFuture.get() : pinnedExamIds;
            if (fallbackPins == null) {
                fallbackPins = pinnedExamIds;
            }
            allExamSummaries = parseAllExamsCatalog(examsJson, fallbackTests, fallbackPins);
            List<EveExamModels.ExamSummary> immediateParsed = parseExamCatalog(examsJson, fallbackTests, fallbackPins);
            EveExamModels.LoadState immediateState = immediateParsed.isEmpty()
                    ? EveExamModels.LoadState.EMPTY
                    : EveExamModels.LoadState.LOADED;
            publishResult(new EveExamModels.ExamCatalogResult(immediateState, immediateParsed, ""));
        }
        JSONArray testsJson = null;
        try {
            testsJson = testsFuture.get();
        } catch (Exception e) {
            EveErrorReporter.report("EveExamRepository", "testsFuture.get failed", e);
        }
        Set<String> fetchedPins = null;
        try {
            fetchedPins = pinsFuture.get();
        } catch (Exception e) {
            EveErrorReporter.report("EveExamRepository", "pinsFuture.get failed", e);
        }
        if (fetchedPins != null) {
            pinnedExamIds = fetchedPins;
        }
        if (testsJson != null) {
            cachedTestsJson = testsJson;
        }
        storage().saveCatalogSnapshot(examsJson, testsJson, pinnedExamIds);
        allExamSummaries = parseAllExamsCatalog(examsJson, testsJson, pinnedExamIds);
        List<EveExamModels.ExamSummary> parsed = parseExamCatalog(examsJson, testsJson, pinnedExamIds);
        lastSuccessLoadMs = System.currentTimeMillis();
        EveExamModels.LoadState state = parsed.isEmpty()
                ? EveExamModels.LoadState.EMPTY
                : EveExamModels.LoadState.LOADED;
        completeCatalogLoading();
        publishResult(new EveExamModels.ExamCatalogResult(state, parsed, ""));
    }

    private void handleCatalogLoadThrowable(Throwable t) {
        completeCatalogLoading();
        FileLog.e("EveExamRepository: failed to load exams", t);
        if (!currentResult.exams.isEmpty()) {
            publishResult(new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADED, currentResult.exams, ""));
        } else {
            publishResult(new EveExamModels.ExamCatalogResult(
                    EveExamModels.LoadState.ERROR,
                    Collections.emptyList(),
                    "Could not load exams from EVE Cloud."));
        }
    }

    private void completeCatalogLoading() {
        activeLoadForceRefresh = false;
        loading.set(false);
        if (pendingForceRefresh.compareAndSet(true, false)) {
            mainHandler.post(() -> loadExams(true));
        }
    }

    @SuppressWarnings("unchecked")
    public List<EveExamModels.GeneratedTestSummary> getCachedTestsForExam(String examId) {
        if (examId == null || examId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String cleanId = examId.trim();
        String cacheKey = "exam_tests_" + cleanId;
        Object mem = parsedMemoryCache.get(cacheKey);
        if (mem instanceof List<?>) {
            return (List<EveExamModels.GeneratedTestSummary>) mem;
        }
        List<EveExamModels.GeneratedTestSummary> fromDb = storage().loadTestsForExam(cleanId);
        if (!fromDb.isEmpty()) {
            parsedMemoryCache.put(cacheKey, fromDb);
        }
        return fromDb;
    }

    public void loadTestsForExam(String examId, ExamTestsCallback callback) {
        withFreshToken(new ApiCallback<List<EveExamModels.GeneratedTestSummary>>() {
            @Override
            public void onComplete(List<EveExamModels.GeneratedTestSummary> data, String errorMessage) {
                if (callback != null) {
                    callback.onLoaded(data != null ? data : Collections.emptyList(), errorMessage != null ? errorMessage : "");
                }
            }
        }, token -> {
            JSONArray arr = backendClient.fetchGeneratedTestsJson(token, examId);
            List<EveExamModels.GeneratedTestSummary> parsed = parseGeneratedTests(arr);
            if (examId != null && !examId.trim().isEmpty() && arr != null) {
                String cleanId = examId.trim();
                storage().replaceTestsForExam(cleanId, arr);
                parsedMemoryCache.put("exam_tests_" + cleanId, Collections.unmodifiableList(parsed));
            }
            mainHandler.post(() -> {
                if (callback != null) {
                    callback.onLoaded(parsed, "");
                }
            });
        });
    }

    public EveExamModels.ExamSummary findExamSummary(String examIdOrAttemptKey) {
        if (examIdOrAttemptKey == null || examIdOrAttemptKey.trim().isEmpty()) {
            return null;
        }
        String raw = examIdOrAttemptKey.trim();
        int sep = raw.indexOf("__");
        String baseExamId = sep > 0 ? raw.substring(0, sep).trim() : raw;
        List<EveExamModels.ExamSummary> list = allExamSummaries;
        if (list == null) {
            return null;
        }
        for (EveExamModels.ExamSummary item : list) {
            if (item != null && (baseExamId.equals(item.id) || raw.equals(item.id))) {
                return item;
            }
        }
        return null;
    }

    public void startOrResumeAttempt(
            String attemptKey,
            String sourceExamId,
            String generatedTestId,
            String resumeAttemptId,
            ApiCallback<EveExamModels.StartAttemptResult> callback) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            postComplete(callback, null, "Invalid test identifier.");
            return;
        }
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("examId", attemptKey.trim());
            if (resumeAttemptId != null && !resumeAttemptId.trim().isEmpty()) {
                payload.put("resumeAttemptId", resumeAttemptId.trim());
            }
            JSONObject root = backendClient.postJsonRoot("/api/attempts/start", token, payload);
            JSONObject data = root != null ? root.optJSONObject("data") : null;
            EveExamModels.StartAttemptResult parsed = parseStartAttemptResult(data, sourceExamId);
            if (!parsed.alreadySubmitted && parsed.questions.isEmpty() && generatedTestId != null && !generatedTestId.trim().isEmpty()) {
                JSONObject detailRoot = backendClient.getJsonRoot("/api/generated-tests/" + urlEncode(generatedTestId.trim()), token);
                JSONObject detailData = detailRoot != null ? detailRoot.optJSONObject("data") : null;
                JSONArray qArr = detailData != null ? detailData.optJSONArray("questions") : null;
                List<EveExamModels.TestQuestion> fallbackQs = parseQuestionsArray(qArr, sourceExamId, generatedTestId);
                parsed = parsed.withQuestions(fallbackQs);
            }
            if (parsed.alreadySubmitted) {
                markSessionCleared(attemptKey);
            } else if (!parsed.questions.isEmpty()) {
                markSessionStarted(attemptKey, parsed.startedAtMs, parsed.timeLimitSeconds, parsed.clientAttemptId);
            }
            postComplete(callback, parsed, "");
        });
    }

    public void pauseAttempt(String attemptKey) {
        final int account = UserConfig.selectedAccount;
        pauseAttemptForIdentity(
                account,
                resolveOwnerUidForAccount(account),
                resolveAccountGeneration(account),
                storageForAccount(account),
                attemptKey);
    }

    public void pauseAttemptForIdentity(
            int expectedAccountSlot,
            @Nullable String expectedOwnerUid,
            long expectedAccountGeneration,
            @Nullable EveStorage explicitStorage,
            @Nullable String attemptKey) {
        pauseAttemptForIdentity(
                expectedAccountSlot, expectedOwnerUid, expectedAccountGeneration, explicitStorage, attemptKey, null);
    }

    public void pauseAttemptForIdentity(
            int expectedAccountSlot,
            @Nullable String expectedOwnerUid,
            long expectedAccountGeneration,
            @Nullable EveStorage explicitStorage,
            @Nullable String attemptKey,
            @Nullable String sessionInstanceId) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        final String cleanOwner = expectedOwnerUid != null ? expectedOwnerUid.trim() : "";
        if (expectedAccountSlot < 0 || cleanOwner.isEmpty()) {
            return;
        }
        if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
            return;
        }
        final String cleanKey = attemptKey.trim();
        final String cleanSessionInstance = sessionInstanceId != null ? sessionInstanceId.trim() : "";
        final EveStorage capturedStorage = explicitStorage != null ? explicitStorage : storageForAccount(expectedAccountSlot);
        markSessionPaused(capturedStorage, cleanKey);
        EveAuthManager.getInstance().ensureStudentToken(expectedAccountSlot, false, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                return;
            }
            if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                return;
            }
            ioExecutor.execute(() -> {
                if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                    return;
                }
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("examId", cleanKey);
                    payload.put("expectedUid", cleanOwner);
                    if (!cleanSessionInstance.isEmpty()) {
                        payload.put("sessionInstanceId", cleanSessionInstance);
                    }
                    backendClient.postJsonRootWithSessionInstance(
                            "/api/attempts/pause", token, cleanSessionInstance, payload);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveExamRepository", "pauseAttempt failed", t);
                }
            });
        });
    }

    public void submitAttempt(
            String attemptKey,
            String examName,
            String category,
            String clientAttemptId,
            JSONArray answersPayload,
            ApiCallback<EveExamModels.AttemptResult> callback) {
        submitAttemptWithStatus(attemptKey, examName, category, clientAttemptId, answersPayload, outcome -> {
            if (callback != null) {
                callback.onComplete(
                        outcome != null && outcome.isCompleted() ? outcome.result : null,
                        outcome != null && !outcome.isCompleted() ? outcome.errorMessage : "");
            }
        });
    }

    public void submitAttemptWithStatus(
            String attemptKey,
            String examName,
            String category,
            String clientAttemptId,
            JSONArray answersPayload,
            @NonNull java.util.function.Consumer<SubmitOutcome> callback) {
        final int capturedAccount = UserConfig.selectedAccount;
        submitAttemptWithStatus(
                capturedAccount,
                resolveOwnerUidForAccount(capturedAccount),
                resolveAccountGeneration(capturedAccount),
                storageForAccount(capturedAccount),
                attemptKey,
                examName,
                category,
                clientAttemptId,
                answersPayload,
                callback);
    }

    public void submitAttemptWithStatus(
            int expectedAccountSlot,
            @Nullable String expectedOwnerUid,
            long expectedAccountGeneration,
            @Nullable EveStorage explicitStorage,
            String attemptKey,
            String examName,
            String category,
            String clientAttemptId,
            JSONArray answersPayload,
            @NonNull java.util.function.Consumer<SubmitOutcome> callback) {
        final String cleanKey = attemptKey != null ? attemptKey.trim() : "";
        final String stableClientAttemptId = (clientAttemptId != null && !clientAttemptId.trim().isEmpty())
                ? clientAttemptId.trim()
                : java.util.UUID.randomUUID().toString();
        if (cleanKey.isEmpty()) {
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED,
                    null,
                    "Invalid test identifier.",
                    false,
                    0L,
                    400,
                    stableClientAttemptId)));
            return;
        }
        final JSONArray safeAnswers = answersPayload != null ? answersPayload : new JSONArray();
        if (safeAnswers.length() > EveExamModels.MAX_EXAM_QUESTIONS) {
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED,
                    null,
                    "Paper exceeds maximum supported question limit (" + EveExamModels.MAX_EXAM_QUESTIONS + ").",
                    false,
                    0L,
                    400,
                    stableClientAttemptId)));
            return;
        }

        final int capturedAccount = expectedAccountSlot;
        final EveStorage capturedStorage = explicitStorage != null ? explicitStorage : storageForAccount(capturedAccount);
        final String capturedOwnerUid = expectedOwnerUid != null ? expectedOwnerUid.trim() : "";
        final long capturedGeneration = expectedAccountGeneration;
        final String safeExamName = examName != null && !examName.trim().isEmpty() ? examName.trim() : "Test";
        final String safeCategory = category != null && !category.trim().isEmpty() ? category.trim() : "General";

        if (capturedAccount < 0 || capturedOwnerUid.isEmpty()) {
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    null,
                    "Sign in again to finalize and save your submission safely.",
                    false,
                    0L,
                    401,
                    stableClientAttemptId)));
            return;
        }

        // Fail closed BEFORE any write or network call if account/owner/generation already shifted.
        if (!isSameAccountAndOwnerAndGeneration(capturedAccount, capturedOwnerUid, capturedGeneration)) {
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    null,
                    "Account changed before submission. Sign in as the original student to submit.",
                    false,
                    0L,
                    401,
                    stableClientAttemptId)));
            return;
        }

        final String flightKey = buildSubmitFlightKey(capturedOwnerUid, cleanKey, stableClientAttemptId);
        // Acquire reservation BEFORE reading/saving/mutating any pending record.
        if (!inFlightSubmitKeys.add(flightKey)) {
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.SUBMITTING,
                    null,
                    "Submission is already in progress. Please wait.",
                    true,
                    0L,
                    0,
                    stableClientAttemptId)));
            return;
        }

        ioExecutor.execute(() -> {
            if (!isSameAccountAndOwnerAndGeneration(capturedAccount, capturedOwnerUid, capturedGeneration)) {
                inFlightSubmitKeys.remove(flightKey);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        null,
                        "Account changed before saving submission. Switch back to the original student to submit.",
                        false,
                        0L,
                        401,
                        stableClientAttemptId)));
                return;
            }

            String displayName = "Student";
            try {
                if (isSameAccountAndOwnerAndGeneration(capturedAccount, capturedOwnerUid, capturedGeneration)) {
                    EveAuthManager auth = EveAuthManager.getInstance();
                    org.telegram.ui.eve.auth.EveUserProfile p = auth.getCachedProfile();
                    if (p != null && capturedOwnerUid.equals(p.uid) && p.displayName != null && !p.displayName.trim().isEmpty()) {
                        displayName = p.displayName.trim();
                    }
                }
            } catch (Throwable ignored) {
            }

            final JSONObject payload;
            try {
                payload = new JSONObject();
                payload.put("examId", cleanKey);
                payload.put("examName", safeExamName);
                payload.put("category", safeCategory);
                payload.put("displayName", displayName);
                payload.put("clientAttemptId", stableClientAttemptId);
                payload.put("sessionInstanceId", stableClientAttemptId);
                payload.put("expectedUid", capturedOwnerUid);
                payload.put("answers", new JSONArray(safeAnswers.toString()));
            } catch (Throwable t) {
                inFlightSubmitKeys.remove(flightKey);
                EveErrorReporter.report("EveExamRepository", "submit payload serialization failed", t);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                        null,
                        "Could not prepare your answers for saving. Do not close this screen.",
                        false,
                        0L,
                        0,
                        stableClientAttemptId)));
                return;
            }

            long now = System.currentTimeMillis();
            EveExamModels.PendingSubmitRecord existing =
                    capturedStorage.loadPendingSubmitRecord(capturedOwnerUid, cleanKey, stableClientAttemptId);
            EveExamModels.PendingSubmitRecord record;
            if (existing != null) {
                record = existing;
            } else {
                record = new EveExamModels.PendingSubmitRecord(
                        capturedOwnerUid,
                        cleanKey,
                        stableClientAttemptId,
                        EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                        0,
                        0L,
                        0,
                        "",
                        now,
                        now,
                        payload.toString());
                // DURABLE SAVE FIRST — strictly before token refresh or network call, non-destructive if-absent.
                boolean savedDurably = capturedStorage.savePendingSubmitRecordIfAbsent(record);
                if (!savedDurably) {
                    inFlightSubmitKeys.remove(flightKey);
                    mainHandler.post(() -> callback.accept(new SubmitOutcome(
                            EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                            null,
                            "Could not save your answers on this device. Free storage space and retry saving.",
                            false,
                            0L,
                            0,
                            stableClientAttemptId)));
                    return;
                }
            }

            executePendingRecordSubmitLocked(
                    capturedAccount,
                    capturedGeneration,
                    capturedStorage,
                    flightKey,
                    record,
                    true,
                    callback);
        });
    }

    @NonNull
    private static String buildSubmitFlightKey(
            @NonNull String ownerUid,
            @NonNull String attemptKey,
            @NonNull String clientAttemptId) {
        return EveStorage.buildOwnerScopeToken(ownerUid)
                + "__" + attemptKey.trim()
                + "__" + EveStorage.buildOwnerScopeToken(clientAttemptId);
    }

    private boolean isSameAccountAndOwner(int capturedAccount, @NonNull String expectedOwnerUid) {
        if (UserConfig.selectedAccount != capturedAccount) {
            return false;
        }
        String liveOwner = resolveOwnerUidForAccount(capturedAccount);
        return !liveOwner.isEmpty() && expectedOwnerUid.equals(liveOwner);
    }

    private boolean isSameAccountAndOwnerAndGeneration(
            int capturedAccount,
            @NonNull String expectedOwnerUid,
            long capturedGeneration) {
        if (!isSameAccountAndOwner(capturedAccount, expectedOwnerUid)) {
            return false;
        }
        return resolveAccountGeneration(capturedAccount) == capturedGeneration;
    }

    private void postOutcomeSuppressedIfStale(
            int capturedAccount,
            @NonNull String expectedOwnerUid,
            long capturedGeneration,
            @NonNull java.util.function.Consumer<SubmitOutcome> callback,
            @NonNull SubmitOutcome outcome) {
        mainHandler.post(() -> {
            if (outcome.isCompleted()
                    && !isSameAccountAndOwnerAndGeneration(capturedAccount, expectedOwnerUid, capturedGeneration)) {
                // Never present a stale student's authoritative AttemptResult after an account switch.
                callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        null,
                        "Account changed before displaying result. Sign in as the original student to view it.",
                        true,
                        0L,
                        200,
                        outcome.clientAttemptId));
                return;
            }
            callback.accept(outcome);
        });
    }

    private void executePendingRecordSubmit(
            int capturedAccount,
            long capturedGeneration,
            @NonNull EveStorage capturedStorage,
            @NonNull EveExamModels.PendingSubmitRecord record,
            boolean allowRetryOn401,
            @NonNull java.util.function.Consumer<SubmitOutcome> callback) {
        final String flightKey = buildSubmitFlightKey(record.ownerUid, record.attemptKey, record.clientAttemptId);
        if (!inFlightSubmitKeys.add(flightKey)) {
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.SUBMITTING,
                    null,
                    "Submission is already in progress. Please wait.",
                    true,
                    0L,
                    0,
                    record.clientAttemptId)));
            return;
        }
        executePendingRecordSubmitLocked(
                capturedAccount,
                capturedGeneration,
                capturedStorage,
                flightKey,
                record,
                allowRetryOn401,
                callback);
    }

    private void executePendingRecordSubmitLocked(
            int capturedAccount,
            long capturedGeneration,
            @NonNull EveStorage capturedStorage,
            @NonNull String flightKey,
            @NonNull EveExamModels.PendingSubmitRecord record,
            boolean allowRetryOn401,
            @NonNull java.util.function.Consumer<SubmitOutcome> callback) {
        if (!isSameAccountAndOwnerAndGeneration(capturedAccount, record.ownerUid, capturedGeneration)) {
            inFlightSubmitKeys.remove(flightKey);
            EveExamModels.PendingSubmitRecord authPending = record.withState(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    record.retryCount,
                    0L,
                    401,
                    "Account changed before submission. Sign in as the original student to submit.",
                    System.currentTimeMillis());
            capturedStorage.updatePendingSubmitRecordIfMatching(record, authPending);
            mainHandler.post(() -> callback.accept(new SubmitOutcome(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    null,
                    authPending.lastError,
                    true,
                    0L,
                    401,
                    record.clientAttemptId)));
            return;
        }

        long startNow = Math.max(System.currentTimeMillis(), record.updatedAtMs + 1L);
        EveExamModels.PendingSubmitRecord submittingRecord = record.withState(
                EveExamModels.PendingSubmitState.SUBMITTING,
                record.retryCount,
                0L,
                record.lastHttpStatus,
                "",
                startNow);
        if (!capturedStorage.updatePendingSubmitRecordIfMatching(record, submittingRecord)) {
            // Keep flightKey reservation held across CAS reload + retry so no concurrent duplicate
            // POST can slip in while we reconcile or transition state.
            EveExamModels.PendingSubmitRecord latest =
                    capturedStorage.loadPendingSubmitRecord(record.ownerUid, record.attemptKey, record.clientAttemptId);
            if (latest == null) {
                inFlightSubmitKeys.remove(flightKey);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.FINALIZED_PENDING,
                        null,
                        "Pending submission state changed. Retry to verify status.",
                        false,
                        0L,
                        0,
                        record.clientAttemptId)));
                return;
            }
            if (!isSameAccountAndOwnerAndGeneration(capturedAccount, latest.ownerUid, capturedGeneration)) {
                inFlightSubmitKeys.remove(flightKey);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        null,
                        "Account changed before submission. Sign in as the original student to submit.",
                        true,
                        0L,
                        401,
                        latest.clientAttemptId)));
                return;
            }
            EveExamModels.PendingSubmitRecord refreshed = latest.withState(
                    EveExamModels.PendingSubmitState.SUBMITTING,
                    latest.retryCount,
                    0L,
                    latest.lastHttpStatus,
                    "",
                    Math.max(System.currentTimeMillis(), latest.updatedAtMs + 1L));
            if (!capturedStorage.updatePendingSubmitRecordIfMatching(latest, refreshed)) {
                inFlightSubmitKeys.remove(flightKey);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.SUBMITTING,
                        null,
                        "Submission state updated concurrently. Please wait and retry.",
                        true,
                        0L,
                        0,
                        record.clientAttemptId)));
                return;
            }
            submittingRecord = refreshed;
        }

        final EveExamModels.PendingSubmitRecord activeSubmitting = submittingRecord;
        resolveTokenForAccount(capturedAccount, !allowRetryOn401, (token, tokenErr) -> {
            if (token == null || token.trim().isEmpty()) {
                inFlightSubmitKeys.remove(flightKey);
                String msg = (tokenErr != null && !tokenErr.trim().isEmpty())
                        ? tokenErr.trim()
                        : "Could not verify your session. Sign in with the same account to submit.";
                EveExamModels.PendingSubmitRecord authRec = activeSubmitting.withState(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        activeSubmitting.retryCount,
                        0L,
                        401,
                        msg,
                        Math.max(System.currentTimeMillis(), activeSubmitting.updatedAtMs + 1L));
                capturedStorage.updatePendingSubmitRecordIfMatching(activeSubmitting, authRec);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        null,
                        msg,
                        true,
                        0L,
                        401,
                        activeSubmitting.clientAttemptId)));
                return;
            }

            if (!isSameAccountAndOwnerAndGeneration(capturedAccount, activeSubmitting.ownerUid, capturedGeneration)) {
                inFlightSubmitKeys.remove(flightKey);
                EveExamModels.PendingSubmitRecord authRec = activeSubmitting.withState(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        activeSubmitting.retryCount,
                        0L,
                        401,
                        "Account changed during token refresh. Saved answers preserved for the original student.",
                        Math.max(System.currentTimeMillis(), activeSubmitting.updatedAtMs + 1L));
                capturedStorage.updatePendingSubmitRecordIfMatching(activeSubmitting, authRec);
                mainHandler.post(() -> callback.accept(new SubmitOutcome(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        null,
                        authRec.lastError,
                        true,
                        0L,
                        401,
                        activeSubmitting.clientAttemptId)));
                return;
            }

            ioExecutor.execute(() -> {
                try {
                    JSONObject payload = new JSONObject(activeSubmitting.payloadJson);
                    String submitSessionInst = payload.optString("sessionInstanceId", "").trim();
                    if (submitSessionInst.isEmpty() && activeSubmitting.clientAttemptId != null) {
                        submitSessionInst = activeSubmitting.clientAttemptId.trim();
                    }
                    JSONObject root = backendClient.postJsonRootWithSessionInstance(
                            "/api/attempts/submit", token, submitSessionInst, payload);
                    SubmitOutcome outcome = finalizeConfirmedSubmission(
                            capturedAccount,
                            capturedGeneration,
                            capturedStorage,
                            activeSubmitting,
                            payload,
                            root);
                    inFlightSubmitKeys.remove(flightKey);
                    postOutcomeSuppressedIfStale(
                            capturedAccount, activeSubmitting.ownerUid, capturedGeneration, callback, outcome);
                } catch (EveBackendClient.BackendException be) {
                    if (be.unauthorized && allowRetryOn401
                            && isSameAccountAndOwnerAndGeneration(capturedAccount, activeSubmitting.ownerUid, capturedGeneration)) {
                        executePendingRecordSubmitLocked(
                                capturedAccount,
                                capturedGeneration,
                                capturedStorage,
                                flightKey,
                                activeSubmitting,
                                false,
                                callback);
                        return;
                    }
                    SubmitOutcome failureOutcome = handleSubmitBackendFailure(capturedStorage, activeSubmitting, be);
                    inFlightSubmitKeys.remove(flightKey);
                    postOutcomeSuppressedIfStale(
                            capturedAccount, activeSubmitting.ownerUid, capturedGeneration, callback, failureOutcome);
                } catch (Throwable t) {
                    long now = Math.max(System.currentTimeMillis(), activeSubmitting.updatedAtMs + 1L);
                    int nextRetries = activeSubmitting.retryCount + 1;
                    long backoff = computeRetryBackoffMs(nextRetries, 0L);
                    String msg = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                            ? t.getMessage().trim()
                            : "Network error while submitting. Answers remain safely saved on this device.";
                    EveExamModels.PendingSubmitRecord retryRec = activeSubmitting.withState(
                            EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                            nextRetries,
                            now + backoff,
                            0,
                            msg,
                            now);
                    capturedStorage.updatePendingSubmitRecordIfMatching(activeSubmitting, retryRec);
                    inFlightSubmitKeys.remove(flightKey);
                    postOutcomeSuppressedIfStale(
                            capturedAccount,
                            activeSubmitting.ownerUid,
                            capturedGeneration,
                            callback,
                            new SubmitOutcome(
                                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                                    null,
                                    msg,
                                    true,
                                    backoff,
                                    0,
                                    activeSubmitting.clientAttemptId));
                }
            });
        });
    }

    @NonNull
    private SubmitOutcome handleSubmitBackendFailure(
            @NonNull EveStorage capturedStorage,
            @NonNull EveExamModels.PendingSubmitRecord record,
            @NonNull EveBackendClient.BackendException be) {
        long now = Math.max(System.currentTimeMillis(), record.updatedAtMs + 1L);
        String msg = be.getMessage() != null && !be.getMessage().trim().isEmpty()
                ? be.getMessage().trim()
                : "Submission request failed.";
        if (be.unauthorized) {
            EveExamModels.PendingSubmitRecord authRec = record.withState(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    record.retryCount,
                    0L,
                    be.httpStatus > 0 ? be.httpStatus : 401,
                    msg,
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, authRec);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    null,
                    msg,
                    true,
                    0L,
                    authRec.lastHttpStatus,
                    record.clientAttemptId);
        }
        if (be.kind == EveBackendClient.ErrorKind.UPGRADE_REQUIRED
                || be.kind == EveBackendClient.ErrorKind.SESSION_CONFLICT) {
            EveExamModels.PendingSubmitRecord rejectedRec = record.withState(
                    EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED,
                    record.retryCount,
                    0L,
                    be.httpStatus,
                    msg,
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, rejectedRec);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED,
                    null,
                    msg,
                    true,
                    0L,
                    be.httpStatus,
                    record.clientAttemptId);
        }
        if (be.isRetryableSubmissionError()) {
            int nextRetries = record.retryCount + 1;
            long backoff = computeRetryBackoffMs(nextRetries, be.retryAfterMs);
            EveExamModels.PendingSubmitRecord retryRec = record.withState(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    nextRetries,
                    now + backoff,
                    be.httpStatus,
                    msg,
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, retryRec);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    null,
                    msg,
                    true,
                    be.retryAfterMs > 0L ? be.retryAfterMs : backoff,
                    be.httpStatus,
                    record.clientAttemptId);
        }
        // Non-retryable 4xx (400, 403, 404, 409, 422, ACCOUNT_DISABLED): stop auto-retry loop, preserve payload.
        EveExamModels.PendingSubmitRecord rejectedRec = record.withState(
                EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED,
                record.retryCount,
                0L,
                be.httpStatus,
                msg,
                now);
        capturedStorage.updatePendingSubmitRecordIfMatching(record, rejectedRec);
        return new SubmitOutcome(
                EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED,
                null,
                msg,
                true,
                0L,
                be.httpStatus,
                record.clientAttemptId);
    }

    private static int readStrictNonNegativeInt(@NonNull JSONObject obj, @NonNull String key) {
        if (!obj.has(key) || obj.isNull(key)) {
            return -1;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0 || Math.rint(d) != d || d > Integer.MAX_VALUE) {
                return -1;
            }
            return (int) d;
        }
        return -1;
    }

    @Nullable
    public static String validateAuthoritativeSubmitData(
            @Nullable JSONObject rawData,
            @NonNull String expectedExamId) {
        return validateAuthoritativeSubmitData(rawData, expectedExamId, "", "");
    }

    @Nullable
    public static String validateAuthoritativeSubmitData(
            @Nullable JSONObject rawData,
            @NonNull String expectedExamId,
            @Nullable String expectedClientAttemptId,
            @Nullable String expectedServerSessionId) {
        if (rawData == null) {
            return "Server returned an empty submission result.";
        }
        String attemptId = firstNonEmpty(rawData, "attemptId", "id");
        if (attemptId.isEmpty()) {
            return "Server result is missing attemptId.";
        }
        // Score 0 and valid negative scores under negative-marking rules are accepted;
        // only missing, non-numeric, boolean, string, NaN, or Infinite values are rejected.
        if (!rawData.has("score") || rawData.isNull("score") || !(rawData.opt("score") instanceof Number)) {
            return "Server result is missing a valid numeric score.";
        }
        double scoreVal = ((Number) rawData.opt("score")).doubleValue();
        if (Double.isNaN(scoreVal) || Double.isInfinite(scoreVal)) {
            return "Server result contains an invalid score.";
        }
        String returnedExamId = cleanOptString(rawData, "examId", "");
        if (returnedExamId.isEmpty()) {
            return "Server result is missing examId.";
        }
        if (!expectedExamId.isEmpty() && !expectedExamId.equals(returnedExamId)) {
            return "Server result belongs to a different test.";
        }
        String cleanExpectedCid = expectedClientAttemptId != null ? expectedClientAttemptId.trim() : "";
        if (!cleanExpectedCid.isEmpty()) {
            String returnedCid = cleanOptString(rawData, "clientAttemptId", "");
            if (returnedCid.isEmpty()) {
                return "Server result is missing clientAttemptId.";
            }
            if (!cleanExpectedCid.equals(returnedCid)) {
                return "Server result belongs to a different attempt ID.";
            }
        }
        String cleanExpectedSess = expectedServerSessionId != null ? expectedServerSessionId.trim() : "";
        if (!cleanExpectedSess.isEmpty()) {
            String returnedSess = cleanOptString(rawData, "serverSessionId", "");
            if (returnedSess.isEmpty()) {
                return "Server result is missing serverSessionId.";
            }
            if (!cleanExpectedSess.equals(returnedSess)) {
                return "Server result belongs to a different server session.";
            }
        }
        int totalVal = readStrictNonNegativeInt(rawData, "total");
        if (totalVal < 0) {
            return "Server result contains an invalid question total.";
        }
        int c = readStrictNonNegativeInt(rawData, "correct");
        int w = readStrictNonNegativeInt(rawData, "wrong");
        int u = readStrictNonNegativeInt(rawData, "unattempted");
        if (c < 0 || w < 0 || u < 0) {
            return "Server result is missing required answer counts.";
        }
        // Overflow-safe count consistency check using 64-bit arithmetic.
        if (((long) c + (long) w + (long) u) != (long) totalVal) {
            return "Server result answer breakdown does not match total.";
        }
        if (rawData.has("explicitECount") && !rawData.isNull("explicitECount")) {
            int eCount = readStrictNonNegativeInt(rawData, "explicitECount");
            if (eCount < 0 || eCount > u) {
                return "Server result contains an invalid explicitECount.";
            }
        }
        if (rawData.has("explicitEPenaltyTotal") && !rawData.isNull("explicitEPenaltyTotal")) {
            Object rawEPen = rawData.opt("explicitEPenaltyTotal");
            if (!(rawEPen instanceof Number)) {
                return "Server result contains an invalid explicitEPenaltyTotal.";
            }
            double ePen = ((Number) rawEPen).doubleValue();
            if (Double.isNaN(ePen) || Double.isInfinite(ePen) || ePen < 0.0) {
                return "Server result contains an invalid explicitEPenaltyTotal.";
            }
        }
        JSONArray answersArr = rawData.optJSONArray("answers");
        if (answersArr == null) {
            return "Server result is missing answers breakdown.";
        }
        // Enforce exact answer count match including when total == 0.
        if (answersArr.length() != totalVal) {
            return "Server result answer count does not match total.";
        }
        java.util.Set<String> seenQids = new java.util.HashSet<>();
        for (int i = 0; i < answersArr.length(); i++) {
            Object entry = answersArr.opt(i);
            if (!(entry instanceof JSONObject)) {
                return "Server result contains a malformed answer entry.";
            }
            JSONObject ao = (JSONObject) entry;
            Object qidRaw = ao.opt("questionId");
            if (!(qidRaw instanceof String) || ((String) qidRaw).trim().isEmpty()) {
                return "Server result answer entry is missing questionId.";
            }
            String qid = ((String) qidRaw).trim();
            if (!seenQids.add(qid)) {
                return "Server result contains duplicate questionId entries.";
            }
            if (ao.has("selected") && !ao.isNull("selected") && !(ao.opt("selected") instanceof String)) {
                return "Server result answer entry has invalid selected option.";
            }
            if (ao.has("correct") && !ao.isNull("correct") && !(ao.opt("correct") instanceof String)) {
                return "Server result answer entry has invalid correct option.";
            }
        }
        return null;
    }

    @NonNull
    private SubmitOutcome finalizeConfirmedSubmission(
            int capturedAccount,
            long capturedGeneration,
            @NonNull EveStorage capturedStorage,
            @NonNull EveExamModels.PendingSubmitRecord record,
            @NonNull JSONObject payload,
            @Nullable JSONObject root) {
        long now = Math.max(System.currentTimeMillis(), record.updatedAtMs + 1L);
        JSONObject rawAttemptData = root != null ? root.optJSONObject("data") : null;
        String expectedSess = payload.optString("sessionInstanceId", "").trim();
        String validationError = validateAuthoritativeSubmitData(
                rawAttemptData, record.attemptKey, record.clientAttemptId, expectedSess);
        if (validationError != null) {
            int nextRetries = record.retryCount + 1;
            long backoff = computeRetryBackoffMs(nextRetries, 0L);
            EveExamModels.PendingSubmitRecord retryRec = record.withState(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    nextRetries,
                    now + backoff,
                    200,
                    validationError,
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, retryRec);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    null,
                    validationError + " Your answers remain safely saved for recovery.",
                    true,
                    backoff,
                    200,
                    record.clientAttemptId);
        }

        EveExamModels.AttemptResult result = parseAttemptResult(
                rawAttemptData,
                record.attemptKey,
                payload.optString("examName", "Test"),
                payload.optString("category", "General"),
                payload.optString("displayName", "Student"));
        if (result == null || result.attemptId.trim().isEmpty()) {
            int nextRetries = record.retryCount + 1;
            long backoff = computeRetryBackoffMs(nextRetries, 0L);
            EveExamModels.PendingSubmitRecord retryRec = record.withState(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    nextRetries,
                    now + backoff,
                    200,
                    "Failed to parse authoritative submission result.",
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, retryRec);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    null,
                    "Result could not be read. Your answers remain safely saved for recovery.",
                    true,
                    backoff,
                    200,
                    record.clientAttemptId);
        }

        // ATOMIC OWNER CHECK + RESULT-BEFORE-CLEAR inside EveStorage.dbLock right before SQLite COMMIT.
        final EveStorage.OwnerStillMatchesCheck ownerCheck =
                () -> isSameAccountAndOwnerAndGeneration(capturedAccount, record.ownerUid, capturedGeneration);
        if (!ownerCheck.stillMatches()) {
            EveExamModels.PendingSubmitRecord deferred = record.withState(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    record.retryCount,
                    0L,
                    200,
                    "Account changed before saving result locally. Sign in as the original student to recover it.",
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, deferred);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                    null,
                    deferred.lastError,
                    true,
                    0L,
                    200,
                    record.clientAttemptId);
        }

        boolean committed = capturedStorage.commitAttemptResultAndClearPending(
                result,
                rawAttemptData,
                record.ownerUid,
                record.attemptKey,
                record.clientAttemptId,
                ownerCheck);
        if (!committed) {
            boolean ownerLost = !ownerCheck.stillMatches();
            if (ownerLost) {
                EveExamModels.PendingSubmitRecord deferred = record.withState(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        record.retryCount,
                        0L,
                        200,
                        "Account changed before committing result locally. Sign in as the original student to recover it.",
                        now);
                capturedStorage.updatePendingSubmitRecordIfMatching(record, deferred);
                return new SubmitOutcome(
                        EveExamModels.PendingSubmitState.AUTH_REQUIRED,
                        null,
                        deferred.lastError,
                        true,
                        0L,
                        200,
                        record.clientAttemptId);
            }
            int nextRetries = record.retryCount + 1;
            long backoff = computeRetryBackoffMs(nextRetries, 0L);
            EveExamModels.PendingSubmitRecord retryRec = record.withState(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    nextRetries,
                    now + backoff,
                    200,
                    "Accepted by server, but could not save result on this device yet.",
                    now);
            capturedStorage.updatePendingSubmitRecordIfMatching(record, retryRec);
            return new SubmitOutcome(
                    EveExamModels.PendingSubmitState.RETRYABLE_FAILURE,
                    null,
                    "Result could not be saved on this device. Retry to recover your saved result safely.",
                    true,
                    backoff,
                    200,
                    record.clientAttemptId);
        }

        // Side effects ONLY AFTER durable local commit succeeded.
        capturedStorage.invalidateLeaderboard("overall");
        capturedStorage.invalidateLeaderboard(record.attemptKey);
        int sep = record.attemptKey.indexOf("__");
        if (sep > 0) {
            capturedStorage.invalidateLeaderboard(record.attemptKey.substring(0, sep));
        }
        capturedStorage.clearSyncVersion();
        clearLocalDraftIfMatching(record.ownerUid, record.attemptKey, record.clientAttemptId);

        if (isSameAccountAndOwnerAndGeneration(capturedAccount, record.ownerUid, capturedGeneration)) {
            parsedMemoryCache.remove("leaderboard_overall");
            parsedMemoryCache.remove("leaderboard_" + record.attemptKey);
            if (sep > 0) {
                parsedMemoryCache.remove("leaderboard_" + record.attemptKey.substring(0, sep));
            }
            recentSubmittedAttempts.put(record.attemptKey, result);
            markSessionClearedInMemory(record.attemptKey);
        }

        return new SubmitOutcome(
                EveExamModels.PendingSubmitState.COMPLETED,
                result,
                "",
                true,
                0L,
                200,
                record.clientAttemptId);
    }

    public void resetForReattempt(String attemptKey, ApiCallback<Boolean> callback) {
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("examId", attemptKey);
            backendClient.postJsonRoot("/api/attempts/reset", token, payload);
            if (attemptKey != null) {
                recentSubmittedAttempts.remove(attemptKey.trim());
            }
            storage().clearSyncVersion();
            postComplete(callback, Boolean.TRUE, "");
        });
    }

    @NonNull
    @SuppressWarnings("unchecked")
    public List<EveExamModels.AttemptResult> getCachedAttemptHistory() {
        Object mem = parsedMemoryCache.get("attempt_history");
        if (mem instanceof List<?>) {
            return mergeRecentAttempts((List<EveExamModels.AttemptResult>) mem);
        }
        // Avoid blocking the Android main thread on SQLite disk hydration during fragment creation.
        Looper mainLooper = Looper.getMainLooper();
        if (mainLooper != null && Looper.myLooper() == mainLooper) {
            hydrateAttemptHistoryAsync(null);
            return mergeRecentAttempts(Collections.emptyList());
        }
        return mergeRecentAttempts(hydrateAttemptHistoryFromDisk());
    }

    public void hydrateAttemptHistoryAsync(@Nullable ApiCallback<List<EveExamModels.AttemptResult>> callback) {
        if (!attemptHistoryHydrating.compareAndSet(false, true)) {
            if (callback != null) {
                Object mem = parsedMemoryCache.get("attempt_history");
                if (mem instanceof List<?>) {
                    @SuppressWarnings("unchecked")
                    List<EveExamModels.AttemptResult> list = mergeRecentAttempts((List<EveExamModels.AttemptResult>) mem);
                    postComplete(callback, list, "");
                }
            }
            return;
        }
        ioExecutor.execute(() -> {
            try {
                List<EveExamModels.AttemptResult> loaded = hydrateAttemptHistoryFromDisk();
                if (callback != null) {
                    postComplete(callback, mergeRecentAttempts(loaded), "");
                }
            } finally {
                attemptHistoryHydrating.set(false);
            }
        });
    }

    private List<EveExamModels.AttemptResult> hydrateAttemptHistoryFromDisk() {
        List<EveExamModels.AttemptResult> cached = Collections.emptyList();
        try {
            cached = storage().loadAttempts();
            if (!cached.isEmpty()) {
                parsedMemoryCache.put("attempt_history", cached);
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getCachedAttemptHistory load failed", t);
        }
        return cached;
    }

    public void loadAttemptHistory(ApiCallback<List<EveExamModels.AttemptResult>> callback) {
        withFreshToken(callback, token -> {
            JSONObject root = backendClient.getJsonRoot("/api/attempts", token);
            JSONArray dataArr = root.optJSONArray("data");
            List<EveExamModels.AttemptResult> parsed = parseAttemptHistory(dataArr);
            if (dataArr != null) {
                storage().replaceAttempts(dataArr);
                parsedMemoryCache.put("attempt_history", Collections.unmodifiableList(parsed));
            }
            List<EveExamModels.AttemptResult> list = mergeRecentAttempts(parsed);
            postComplete(callback, list, "");
        });
    }

    @NonNull
    private List<EveExamModels.AttemptResult> mergeRecentAttempts(@Nullable List<EveExamModels.AttemptResult> base) {
        if (recentSubmittedAttempts.isEmpty()) {
            return base != null ? base : Collections.emptyList();
        }
        List<EveExamModels.AttemptResult> merged = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (Map.Entry<String, EveExamModels.AttemptResult> entry : recentSubmittedAttempts.entrySet()) {
            EveExamModels.AttemptResult r = entry.getValue();
            if (r != null) {
                merged.add(r);
                seenKeys.add(entry.getKey());
            }
        }
        if (base != null) {
            for (EveExamModels.AttemptResult item : base) {
                if (item != null && !seenKeys.contains(item.examId)) {
                    merged.add(item);
                }
            }
        }
        return merged;
    }

    public void loadAttemptById(String attemptId, ApiCallback<EveExamModels.AttemptResult> callback) {
        final String cleanId = attemptId != null ? attemptId.trim() : "";
        if (cleanId.isEmpty()) {
            callback.onComplete(null, "Submitted result not found.");
            return;
        }
        withFreshToken(callback, token -> {
            try {
                JSONObject root = backendClient.getJsonRoot("/api/attempts/detail/" + urlEncode(cleanId), token);
                JSONObject dataObj = root != null ? root.optJSONObject("data") : null;
                if (dataObj != null) {
                    EveExamModels.AttemptResult parsed = parseAttemptResult(
                            dataObj, "", "Mock Test", "General", "Student");
                    if (parsed != null) {
                        postComplete(callback, parsed, "");
                        return;
                    }
                }
            } catch (EveBackendClient.BackendException be) {
                if (be.httpStatus == 404) {
                    postComplete(callback, null, "Submitted result not found.");
                    return;
                }
                // Fall back to full history lookup on older servers without /detail/:attemptId.
            } catch (Throwable ignored) {
            }
            JSONObject root = backendClient.getJsonRoot("/api/attempts", token);
            JSONArray dataArr = root != null ? root.optJSONArray("data") : null;
            List<EveExamModels.AttemptResult> parsed = parseAttemptHistory(dataArr);
            if (dataArr != null) {
                storage().replaceAttempts(dataArr);
                parsedMemoryCache.put("attempt_history", Collections.unmodifiableList(parsed));
            }
            for (EveExamModels.AttemptResult item : mergeRecentAttempts(parsed)) {
                if (cleanId.equals(item.attemptId)) {
                    postComplete(callback, item, "");
                    return;
                }
            }
            postComplete(callback, null, "Submitted result not found.");
        });
    }

    @NonNull
    @SuppressWarnings("unchecked")
    public Map<String, EveExamModels.AttemptSessionSummary> getCachedAttemptSessions() {
        Map<String, EveExamModels.AttemptSessionSummary> base;
        Object mem = parsedMemoryCache.get("attempt_sessions");
        if (mem instanceof Map<?, ?>) {
            base = (Map<String, EveExamModels.AttemptSessionSummary>) mem;
        } else {
            base = hydrateAttemptSessionsFromDisk();
        }
        return mergeSessions(base);
    }

    @Nullable
    public EveExamModels.AttemptSessionSummary getActiveSessionForKey(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return null;
        }
        return getCachedAttemptSessions().get(attemptKey.trim());
    }

    public void loadAttemptSessions(ApiCallback<Map<String, EveExamModels.AttemptSessionSummary>> callback) {
        withFreshToken(callback, token -> {
            Map<String, EveExamModels.AttemptSessionSummary> merged = fetchAttemptSessionsWithToken(token);
            postComplete(callback, merged, "");
        });
    }

    Map<String, EveExamModels.AttemptSessionSummary> fetchAttemptSessionsWithToken(String token) throws Exception {
        long gen = sessionsGeneration.get();
        JSONObject root = backendClient.getJsonRoot("/api/attempts/sessions", token);
        JSONArray dataArr = root != null ? root.optJSONArray("data") : null;
        Map<String, EveExamModels.AttemptSessionSummary> parsed = parseAttemptSessions(dataArr);
        if (sessionsGeneration.get() == gen) {
            storage().replaceSessions(dataArr != null ? dataArr : new JSONArray());
            parsedMemoryCache.put("attempt_sessions", Collections.unmodifiableMap(parsed));
            recentActiveSessions.clear();
            recentlyClearedSessions.clear();
            hasAuthoritativeServerSessions = true;
            pruneStaleLocalDrafts(parsed);
        }
        return getCachedAttemptSessions();
    }

    @NonNull
    private Map<String, EveExamModels.AttemptSessionSummary> hydrateAttemptSessionsFromDisk() {
        Map<String, EveExamModels.AttemptSessionSummary> cached = Collections.emptyMap();
        try {
            cached = storage().loadSessions();
            if (!cached.isEmpty()) {
                parsedMemoryCache.put("attempt_sessions", cached);
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getCachedAttemptSessions load failed", t);
        }
        return cached;
    }

    @NonNull
    private Map<String, EveExamModels.AttemptSessionSummary> mergeSessions(
            @Nullable Map<String, EveExamModels.AttemptSessionSummary> serverBase) {
        Map<String, EveExamModels.AttemptSessionSummary> merged = new LinkedHashMap<>();
        if (serverBase != null) {
            for (Map.Entry<String, EveExamModels.AttemptSessionSummary> entry : serverBase.entrySet()) {
                if (entry.getValue() != null && !recentlyClearedSessions.contains(entry.getKey())) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
        }
        for (Map.Entry<String, EveExamModels.AttemptSessionSummary> entry : recentActiveSessions.entrySet()) {
            if (entry.getValue() != null && !recentlyClearedSessions.contains(entry.getKey())) {
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        if (!hasAuthoritativeServerSessions) {
            for (Map.Entry<String, EveExamModels.AttemptSessionSummary> entry : getLocalDraftSessions().entrySet()) {
                String k = entry.getKey();
                if (entry.getValue() != null && !recentlyClearedSessions.contains(k) && !merged.containsKey(k)) {
                    merged.put(k, entry.getValue());
                }
            }
        }
        return Collections.unmodifiableMap(merged);
    }

    @NonNull
    public static Map<String, EveExamModels.AttemptSessionSummary> parseAttemptSessions(@Nullable JSONArray arr) {
        Map<String, EveExamModels.AttemptSessionSummary> out = new LinkedHashMap<>();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String examId = firstNonEmpty(obj, "examId", "exam_key");
            if (examId.trim().isEmpty()) continue;
            String cleanId = examId.trim();
            long startedAt = obj.optLong("startedAt", obj.optLong("started_at", 0L));
            int limitSec = obj.optInt("timeLimitSeconds", obj.optInt("time_limit_seconds", 0));
            int accumSec = obj.optInt("accumulatedActiveSeconds", obj.optInt("accumulated_active_seconds", 0));
            long updatedAt = obj.optLong("updatedAt", Math.max(startedAt, obj.optLong("lastResumedAt", obj.optLong("last_resumed_at", 0L))));
            String status = cleanOptString(obj, "status", "RUNNING");
            String cid = firstNonEmpty(obj, "clientAttemptId", "session_instance_id");
            out.put(cleanId, new EveExamModels.AttemptSessionSummary(
                    cleanId,
                    status,
                    startedAt,
                    limitSec,
                    accumSec,
                    updatedAt,
                    cid,
                    false
            ));
        }
        return out;
    }

    private void markSessionStarted(@Nullable String attemptKey, long startedAtMs, int timeLimitSeconds, @Nullable String clientAttemptId) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        sessionsGeneration.incrementAndGet();
        recentlyClearedSessions.remove(cleanKey);
        EveExamModels.AttemptSessionSummary prev = recentActiveSessions.get(cleanKey);
        int accum = prev != null ? prev.accumulatedActiveSeconds : 0;
        long now = System.currentTimeMillis();
        EveExamModels.AttemptSessionSummary summary = new EveExamModels.AttemptSessionSummary(
                cleanKey,
                "RUNNING",
                startedAtMs > 0L ? startedAtMs : now,
                timeLimitSeconds,
                accum,
                now,
                clientAttemptId,
                false
        );
        recentActiveSessions.put(cleanKey, summary);
        storage().upsertSession(summary);
        storage().clearSyncVersion();
    }

    private void markSessionPaused(@Nullable String attemptKey) {
        markSessionPaused(storage(), attemptKey);
    }

    private void markSessionPaused(@NonNull EveStorage targetStorage, @Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        sessionsGeneration.incrementAndGet();
        recentlyClearedSessions.remove(cleanKey);
        EveExamModels.AttemptSessionSummary prev = getActiveSessionForKey(cleanKey);
        long now = System.currentTimeMillis();
        EveExamModels.AttemptSessionSummary summary = new EveExamModels.AttemptSessionSummary(
                cleanKey,
                "PAUSED",
                prev != null ? prev.startedAtMs : now,
                prev != null ? prev.timeLimitSeconds : 0,
                prev != null ? prev.accumulatedActiveSeconds : 0,
                now,
                prev != null ? prev.clientAttemptId : "",
                prev != null && prev.fromLocalDraft
        );
        recentActiveSessions.put(cleanKey, summary);
        targetStorage.upsertSession(summary);
        targetStorage.clearSyncVersion();
    }

    private void markSessionClearedInMemory(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        sessionsGeneration.incrementAndGet();
        recentlyClearedSessions.add(cleanKey);
        recentActiveSessions.remove(cleanKey);
        Object mem = parsedMemoryCache.get("attempt_sessions");
        if (mem instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<String, EveExamModels.AttemptSessionSummary> prevMap = (Map<String, EveExamModels.AttemptSessionSummary>) mem;
            if (prevMap.containsKey(cleanKey)) {
                Map<String, EveExamModels.AttemptSessionSummary> copy = new LinkedHashMap<>(prevMap);
                copy.remove(cleanKey);
                parsedMemoryCache.put("attempt_sessions", Collections.unmodifiableMap(copy));
            }
        }
    }

    private void markSessionCleared(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        EveExamModels.AttemptSessionSummary prev = getActiveSessionForKey(cleanKey);
        String expectedCid = prev != null ? prev.clientAttemptId : "";
        markSessionClearedInMemory(cleanKey);
        if (!expectedCid.isEmpty()) {
            storage().deleteSessionIfMatching(cleanKey, expectedCid);
            clearLocalDraftIfMatching(getCurrentOwnerUid(), cleanKey, expectedCid);
        }
    }

    /**
     * Fails closed instead of passing an empty expectedClientAttemptId (which would never match
     * or could accidentally risk unbound draft deletion).
     */
    public void clearLocalDraft(@Nullable String attemptKey) {
        // Intentionally no-op: callers must supply exact (ownerUid, attemptKey, expectedClientAttemptId)
        // via clearLocalDraftIfMatching(...) so unresolved or newer drafts are never discarded.
    }

    public boolean clearLocalDraftIfMatching(
            @Nullable String ownerUid,
            @Nullable String attemptKey,
            @Nullable String expectedClientAttemptId) {
        String cleanAttempt = attemptKey != null ? attemptKey.trim() : "";
        String cleanOwner = ownerUid != null ? ownerUid.trim() : "";
        String cleanCid = expectedClientAttemptId != null ? expectedClientAttemptId.trim() : "";
        if (cleanAttempt.isEmpty() || cleanOwner.isEmpty() || cleanCid.isEmpty()) {
            return false;
        }
        String scopedKey = buildDraftPrefsKey(cleanOwner, cleanAttempt);
        if (scopedKey.isEmpty()) {
            return false;
        }
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE);
                String existingRaw = prefs.getString(scopedKey, "");
                if (existingRaw == null || existingRaw.trim().isEmpty()) {
                    return true;
                }
                final JSONObject obj;
                try {
                    obj = new JSONObject(existingRaw);
                } catch (Throwable malformed) {
                    // Quarantine malformed drafts instead of deleting potentially recoverable data.
                    return false;
                }
                String savedCid = cleanOptString(obj, "clientAttemptId", "");
                if (savedCid.isEmpty() || !cleanCid.equals(savedCid)) {
                    // Never delete an unbound draft or a newer attempt's draft for the same exam.
                    return false;
                }
                return prefs.edit().remove(scopedKey).commit();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @NonNull
    private Map<String, EveExamModels.AttemptSessionSummary> getLocalDraftSessions() {
        Map<String, EveExamModels.AttemptSessionSummary> out = new LinkedHashMap<>();
        String ownerUid = getCurrentOwnerUid();
        String ownerPrefix = buildDraftOwnerPrefix(ownerUid);
        if (ownerPrefix.isEmpty()) {
            return out;
        }
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return out;
            }
            Map<String, ?> all = ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE).getAll();
            if (all == null || all.isEmpty()) {
                return out;
            }
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                if (key == null || !key.startsWith(ownerPrefix)) {
                    continue;
                }
                String attemptKey = key.substring(ownerPrefix.length()).trim();
                if (attemptKey.isEmpty() || !(entry.getValue() instanceof String)) {
                    continue;
                }
                String raw = ((String) entry.getValue()).trim();
                if (raw.isEmpty()) {
                    continue;
                }
                try {
                    JSONObject obj = new JSONObject(raw);
                    String savedOwner = cleanOptString(obj, "ownerUid", "");
                    if (!savedOwner.isEmpty() && !ownerUid.equals(savedOwner)) {
                        continue;
                    }
                    String cid = cleanOptString(obj, "clientAttemptId", "");
                    int limitSec = Math.max(0, obj.optInt("timeLimitSeconds", 0));
                    long startedAtMs = Math.max(0L, obj.optLong("startedAtWallMs", 0L));
                    out.put(attemptKey, new EveExamModels.AttemptSessionSummary(
                            attemptKey,
                            obj.optBoolean("attemptFinalized", false) ? "PENDING_SUBMIT" : "PAUSED",
                            startedAtMs,
                            limitSec,
                            0,
                            0L,
                            cid,
                            true
                    ));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getLocalDraftSessions failed", t);
        }
        return out;
    }

    private void pruneStaleLocalDrafts(@NonNull Map<String, EveExamModels.AttemptSessionSummary> serverSessions) {
        String ownerUid = getCurrentOwnerUid();
        String ownerPrefix = buildDraftOwnerPrefix(ownerUid);
        if (ownerPrefix.isEmpty()) {
            return;
        }
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return;
            }
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE);
            Map<String, ?> all = prefs.getAll();
            if (all == null || all.isEmpty()) {
                return;
            }
            SharedPreferences.Editor editor = null;
            EveStorage db = storage();
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                // Only prune the current verified owner's scoped drafts; never touch other owners or legacy unbound drafts.
                if (key == null || !key.startsWith(ownerPrefix)) {
                    continue;
                }
                String attemptKey = key.substring(ownerPrefix.length()).trim();
                if (attemptKey.isEmpty() || serverSessions.containsKey(attemptKey) || recentActiveSessions.containsKey(attemptKey)) {
                    continue;
                }
                // Never prune a draft that has a pending submission or is an offline-started / finalized draft!
                if (db.loadPendingSubmitRecord(ownerUid, attemptKey) != null) {
                    continue;
                }
                if (entry.getValue() instanceof String) {
                    try {
                        JSONObject obj = new JSONObject(((String) entry.getValue()).trim());
                        if (obj.optBoolean("attemptFinalized", false) || obj.optBoolean("offlineAttemptMode", false)) {
                            continue;
                        }
                    } catch (Throwable ignored) {
                        continue;
                    }
                }
                if (editor == null) {
                    editor = prefs.edit();
                }
                editor.remove(key);
            }
            if (editor != null) {
                editor.apply();
            }
        } catch (Throwable ignored) {
        }
    }

    public EveExamModels.LeaderboardTheme getCachedGlobalLeaderboardTheme() {
        EveBackendClient.AppConfigResult cfg = cachedAppConfig;
        if (cfg != null && cfg.leaderboardTheme != null && cfg.leaderboardTheme.hasCustomIcons()) {
            return cfg.leaderboardTheme;
        }
        if (isMainThread()) {
            runOnBackgroundQueue(this::hydrateAppConfigThemeFromDisk);
            return EveExamModels.LeaderboardTheme.EMPTY;
        }
        return hydrateAppConfigThemeFromDisk();
    }

    private EveExamModels.LeaderboardTheme hydrateAppConfigThemeFromDisk() {
        String raw = storage().loadKvCache(EveStorage.KV_APP_CONFIG);
        if (!raw.isEmpty()) {
            try {
                EveBackendClient.AppConfigResult parsed = EveBackendClient.AppConfigResult.fromJson(new JSONObject(raw));
                if (cachedAppConfig == null) {
                    cachedAppConfig = parsed;
                }
                if (parsed.leaderboardTheme != null && parsed.leaderboardTheme.hasCustomIcons()) {
                    return parsed.leaderboardTheme;
                }
            } catch (Throwable ignored) {
            }
        }
        return EveExamModels.LeaderboardTheme.EMPTY;
    }

    public void onLeaderboardThemeUpdated(
            @Nullable String examIdOrNull,
            @Nullable EveExamModels.LeaderboardTheme theme,
            boolean clearPerExamOverrides) {
        onLeaderboardThemeUpdated(examIdOrNull, theme, clearPerExamOverrides, null);
    }

    public void onLeaderboardThemeUpdated(
            @Nullable String examIdOrNull,
            @Nullable EveExamModels.LeaderboardTheme theme,
            boolean clearPerExamOverrides,
            @Nullable Boolean showRankDeltaOverride) {
        EveExamModels.LeaderboardTheme safeTheme = theme != null ? theme : EveExamModels.LeaderboardTheme.EMPTY;
        if (examIdOrNull == null || examIdOrNull.trim().isEmpty()) {
            EveBackendClient.AppConfigResult prev = cachedAppConfig;
            if (prev != null) {
                boolean nextDelta = showRankDeltaOverride != null ? showRankDeltaOverride.booleanValue() : prev.showLeaderboardRankDelta;
                EveBackendClient.AppConfigResult updated = new EveBackendClient.AppConfigResult(
                        prev.maintenanceMode, prev.maintenanceMessage, prev.maintenanceEta,
                        prev.maintenanceStartAt, prev.maintenanceEndAt, prev.maintenanceBannerType,
                        prev.maintenanceAdminBypass, prev.minSupportedVersionCode, prev.latestVersionCode,
                        prev.updateUrl, prev.updateMessage, prev.defaultPublishMode,
                        prev.announcementChannelName, prev.announcementChannelAvatarUrl,
                        prev.announcementChannelAvatarEmoji, prev.officialTelegramChannelUsername,
                        prev.officialTelegramSupportUsername, prev.aiProvider, prev.aiModel,
                        safeTheme, prev.maintenanceAvatarUrl, prev.maintenanceAvatarEmoji,
                        prev.maintenanceAvatarPool, prev.serverTime, prev.clockOffsetMs,
                        prev.hasClockOffset, prev.fetchedElapsedMs, prev.maintenanceTimerStyle, nextDelta,
                        prev.bannersDisabled, prev.popupsDisabled);
                cachedAppConfig = updated;
                storage().saveKvCache(EveStorage.KV_APP_CONFIG, updated.toJson().toString(), false);
            }
            for (Map.Entry<String, Object> entry : parsedMemoryCache.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith("leaderboard_")
                        && (clearPerExamOverrides || key.equals("leaderboard_overall") || key.startsWith("leaderboard_overall__"))
                        && entry.getValue() instanceof EveExamModels.LeaderboardBundle) {
                    EveExamModels.LeaderboardBundle prevBundle = (EveExamModels.LeaderboardBundle) entry.getValue();
                    boolean nextShowDelta = showRankDeltaOverride != null ? showRankDeltaOverride.booleanValue() : prevBundle.showRankDelta;
                    parsedMemoryCache.put(key, new EveExamModels.LeaderboardBundle(
                            prevBundle.entries, prevBundle.stats, safeTheme, prevBundle.period, nextShowDelta, prevBundle.selfPublicId));
                }
            }
        } else {
            String cleanId = examIdOrNull.trim();
            for (Map.Entry<String, Object> entry : parsedMemoryCache.entrySet()) {
                String key = entry.getKey();
                if ((key.equals("leaderboard_" + cleanId) || key.startsWith("leaderboard_" + cleanId + "__"))
                        && entry.getValue() instanceof EveExamModels.LeaderboardBundle) {
                    EveExamModels.LeaderboardBundle prevBundle = (EveExamModels.LeaderboardBundle) entry.getValue();
                    boolean nextShowDelta = showRankDeltaOverride != null ? showRankDeltaOverride.booleanValue() : prevBundle.showRankDelta;
                    parsedMemoryCache.put(key, new EveExamModels.LeaderboardBundle(
                            prevBundle.entries, prevBundle.stats, safeTheme, prevBundle.period, nextShowDelta, prevBundle.selfPublicId));
                }
            }
        }
    }

    public EveExamModels.LeaderboardBundle getCachedLeaderboard(String examIdOrOverall) {
        return getCachedLeaderboard(examIdOrOverall, "all_time");
    }

    public EveExamModels.LeaderboardBundle getCachedLeaderboard(String examIdOrOverall, String period) {
        final String target = (examIdOrOverall == null || examIdOrOverall.trim().isEmpty())
                ? "overall"
                : examIdOrOverall.trim();
        final String cleanPeriod = normalizeLeaderboardPeriod(period);
        final String storageTarget = "all_time".equals(cleanPeriod) ? target : (target + "__p_" + cleanPeriod);
        final String cacheKey = "leaderboard_" + storageTarget;
        Object mem = parsedMemoryCache.get(cacheKey);
        if (mem instanceof EveExamModels.LeaderboardBundle) {
            return (EveExamModels.LeaderboardBundle) mem;
        }
        return hydrateLeaderboardFromDisk(storageTarget, cacheKey, cleanPeriod);
    }

    private static String normalizeLeaderboardPeriod(@Nullable String period) {
        String p = period != null ? period.trim().toLowerCase(java.util.Locale.US) : "";
        if ("weekly".equals(p) || "7d".equals(p)) return "weekly";
        if ("monthly".equals(p) || "30d".equals(p)) return "monthly";
        return "all_time";
    }

    @Nullable
    private EveExamModels.LeaderboardBundle hydrateLeaderboardFromDisk(String storageTarget, String cacheKey, String period) {
        String raw = storage().loadLeaderboardJson(storageTarget);
        if (raw.isEmpty()) {
            return null;
        }
        try {
            JSONObject bundleJson = new JSONObject(raw);
            List<EveExamModels.LeaderboardEntry> entries = parseLeaderboardEntries(bundleJson.optJSONArray("entries"));
            EveExamModels.LeaderboardStats stats = null;
            JSONObject statsObj = bundleJson.optJSONObject("stats");
            if (statsObj != null) {
                if (storageTarget.startsWith("overall") && !statsObj.has("participants") && statsObj.has("totalParticipants")) {
                    int participants = statsObj.optInt("totalParticipants", entries.size());
                    int myRank = statsObj.optInt("rank", 0);
                    double myScore = statsObj.optDouble("score", 0.0);
                    double topperScore = entries.isEmpty() ? myScore : entries.get(0).score;
                    stats = new EveExamModels.LeaderboardStats(
                            participants,
                            topperScore,
                            0.0,
                            myRank > 0 ? myRank : null,
                            myRank > 0 ? myScore : null,
                            null,
                            null
                    );
                } else {
                    stats = parseLeaderboardStats(statsObj);
                }
            }
            JSONObject themeObj = bundleJson.optJSONObject("theme");
            EveExamModels.LeaderboardTheme theme = themeObj != null
                    ? EveExamModels.LeaderboardTheme.fromJson(themeObj)
                    : getCachedGlobalLeaderboardTheme();
            boolean showRankDelta = !bundleJson.has("showRankDelta") || bundleJson.optBoolean("showRankDelta", true);
            String selfPublicId = bundleJson.optString("selfPublicId", stats != null ? stats.selfPublicId : "");
            String resolvedPeriod = bundleJson.optString("period", period);
            EveExamModels.LeaderboardBundle bundle = new EveExamModels.LeaderboardBundle(
                    entries, stats, theme, resolvedPeriod, showRankDelta, selfPublicId);
            parsedMemoryCache.put(cacheKey, bundle);
            return bundle;
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getCachedLeaderboard parse failed", t);
            return null;
        }
    }

    public void loadLeaderboard(String examIdOrOverall, ApiCallback<EveExamModels.LeaderboardBundle> callback) {
        loadLeaderboard(examIdOrOverall, "all_time", false, callback);
    }

    public void loadLeaderboard(String examIdOrOverall, boolean forceRefresh, ApiCallback<EveExamModels.LeaderboardBundle> callback) {
        loadLeaderboard(examIdOrOverall, "all_time", forceRefresh, callback);
    }

    public void loadLeaderboard(
            String examIdOrOverall,
            String period,
            boolean forceRefresh,
            ApiCallback<EveExamModels.LeaderboardBundle> callback) {
        final String target = (examIdOrOverall == null || examIdOrOverall.trim().isEmpty())
                ? "overall"
                : examIdOrOverall.trim();
        final String cleanPeriod = normalizeLeaderboardPeriod(period);
        final String storageTarget = "all_time".equals(cleanPeriod) ? target : (target + "__p_" + cleanPeriod);
        if (forceRefresh) {
            parsedMemoryCache.remove("leaderboard_" + storageTarget);
            storage().invalidateLeaderboard(storageTarget);
        }
        withFreshToken(callback, token -> {
            EveExamModels.LeaderboardBundle bundle = fetchLeaderboardWithToken(target, cleanPeriod, token);
            postComplete(callback, bundle, "");
        });
    }

    EveExamModels.LeaderboardBundle fetchLeaderboardWithToken(String target, String token) throws Exception {
        return fetchLeaderboardWithToken(target, "all_time", token);
    }

    EveExamModels.LeaderboardBundle fetchLeaderboardWithToken(String target, String period, String token) throws Exception {
        String encoded = urlEncode(target);
        String cleanPeriod = normalizeLeaderboardPeriod(period);
        String storageTarget = "all_time".equals(cleanPeriod) ? target : (target + "__p_" + cleanPeriod);
        JSONObject lbRoot = backendClient.getJsonRoot(
                "/api/leaderboard?examId=" + encoded + "&period=" + urlEncode(cleanPeriod) + "&limit=50&includeStats=1",
                token);
        JSONArray entriesArr = lbRoot.optJSONArray("data");
        List<EveExamModels.LeaderboardEntry> entries = parseLeaderboardEntries(entriesArr);
        JSONObject themeObj = lbRoot.optJSONObject("theme");
        EveExamModels.LeaderboardTheme theme = themeObj != null
                ? EveExamModels.LeaderboardTheme.fromJson(themeObj)
                : getCachedGlobalLeaderboardTheme();
        boolean showRankDelta = !lbRoot.has("showRankDelta") || lbRoot.optBoolean("showRankDelta", true);
        String selfPublicId = lbRoot.optString("selfPublicId", "");
        String resolvedPeriod = lbRoot.optString("period", cleanPeriod);

        EveExamModels.LeaderboardStats stats = null;
        JSONObject rawStatsObj = lbRoot.optJSONObject("stats");
        if (rawStatsObj != null) {
            stats = parseLeaderboardStats(rawStatsObj);
            if (selfPublicId.isEmpty() && stats != null) {
                selfPublicId = stats.selfPublicId;
            }
        } else if ("overall".equals(target) && "all_time".equals(cleanPeriod)) {
            JSONObject rankData = lbRoot.optJSONObject("myRank");
            if (rankData == null) {
                try {
                    JSONObject rankRoot = backendClient.getJsonRoot("/api/leaderboard/rank?examId=overall", token);
                    rankData = rankRoot.optJSONObject("data");
                } catch (Exception e) {
                    EveErrorReporter.report("EveExamRepository", "loadLeaderboard overall rank failed", e);
                }
            }
            if (rankData != null) {
                rawStatsObj = rankData;
                int participants = rankData.optInt("totalParticipants", entries.size());
                int myRank = rankData.optInt("rank", 0);
                double myScore = rankData.optDouble("score", 0.0);
                double topperScore = entries.isEmpty() ? myScore : entries.get(0).score;
                Integer myDelta = (rankData.has("rankDelta") && !rankData.isNull("rankDelta")) ? rankData.optInt("rankDelta") : null;
                Double nextGap = (rankData.has("nextRankScoreGap") && !rankData.isNull("nextRankScoreGap")) ? rankData.optDouble("nextRankScoreGap") : null;
                Integer nextRank = (rankData.has("nextRankTargetRank") && !rankData.isNull("nextRankTargetRank")) ? rankData.optInt("nextRankTargetRank") : null;
                Double nextScore = (rankData.has("nextRankScore") && !rankData.isNull("nextRankScore")) ? rankData.optDouble("nextRankScore") : null;
                String rankPubId = rankData.optString("publicId", selfPublicId);
                stats = new EveExamModels.LeaderboardStats(
                        participants, topperScore, 0.0,
                        myRank > 0 ? myRank : null,
                        myRank > 0 ? myScore : null,
                        null, null,
                        Collections.emptyMap(), "auto", false,
                        myDelta, nextGap, nextRank, nextScore, rankPubId
                );
            }
        } else if ("all_time".equals(cleanPeriod)) {
            try {
                JSONObject statsRoot = backendClient.getJsonRoot("/api/leaderboard/stats?examId=" + encoded, token);
                rawStatsObj = statsRoot.optJSONObject("data");
                stats = parseLeaderboardStats(rawStatsObj);
            } catch (Exception e) {
                EveErrorReporter.report("EveExamRepository", "loadLeaderboard exam stats failed", e);
            }
        }
        try {
            JSONObject cacheObj = new JSONObject();
            cacheObj.put("entries", entriesArr != null ? entriesArr : new JSONArray());
            if (rawStatsObj != null) {
                cacheObj.put("stats", rawStatsObj);
            }
            cacheObj.put("theme", theme.toJson());
            cacheObj.put("period", resolvedPeriod);
            cacheObj.put("showRankDelta", showRankDelta);
            cacheObj.put("selfPublicId", selfPublicId);
            storage().saveLeaderboardJson(storageTarget, cacheObj.toString());
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "loadLeaderboard cache write failed", t);
        }
        EveExamModels.LeaderboardBundle bundle = new EveExamModels.LeaderboardBundle(
                entries, stats, theme, resolvedPeriod, showRankDelta, selfPublicId);
        parsedMemoryCache.put("leaderboard_" + storageTarget, bundle);
        return bundle;
    }

    public void toggleBookmark(
            String attemptKey,
            String examName,
            EveExamModels.AttemptAnswerReview answer,
            ApiCallback<Boolean> callback) {
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("questionId", answer.questionId);
            payload.put("examId", attemptKey != null ? attemptKey : "");
            payload.put("examName", examName != null ? examName : "");
            payload.put("questionNumber", answer.number);
            payload.put("questionText", answer.questionText);
            payload.put("questionTextHi", answer.questionTextHi);
            payload.put("topic", answer.topic);
            JSONObject root = backendClient.postJsonRoot("/api/bookmarks/toggle", token, payload);
            JSONObject data = root.optJSONObject("data");
            boolean bookmarked = data != null && data.optBoolean("isBookmarked", false);
            if (!bookmarked && answer.questionId != null) {
                storage().deleteBookmarkLocal(answer.questionId);
            }
            storage().clearSyncVersion();
            postComplete(callback, bookmarked, "");
        });
    }

    public void submitQuestionReport(
            String questionId,
            String examId,
            String examName,
            String questionText,
            String reason,
            String comment,
            ApiCallback<String> callback) {
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("questionId", questionId);
            payload.put("examId", examId != null ? examId : "");
            payload.put("examName", examName != null ? examName : "");
            payload.put("questionText", questionText != null ? questionText : "");
            payload.put("reason", reason);
            payload.put("comment", comment != null ? comment : "");
            JSONObject root = backendClient.postJsonRoot("/api/reports", token, payload);
            String msg = root.optString("message", "Report submitted to EVE review team.");
            postComplete(callback, msg, "");
        });
    }

    public List<EveExamModels.BroadcastItem> getCachedBroadcasts() {
        JSONArray arr = storage().loadBroadcastsJson();
        if (arr.length() == 0) return Collections.emptyList();
        try {
            return parseBroadcastsArray(arr);
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getCachedBroadcasts parse failed", t);
            return Collections.emptyList();
        }
    }

    public static Map<String, Integer> parseReactionsMap(@Nullable JSONObject reactionsObj) {
        if (reactionsObj == null || reactionsObj.length() == 0) {
            return Collections.emptyMap();
        }
        Map<String, Integer> out = new java.util.LinkedHashMap<>();
        java.util.Iterator<String> keys = reactionsObj.keys();
        while (keys.hasNext()) {
            String em = keys.next();
            if (em == null || em.trim().isEmpty()) continue;
            int cnt = reactionsObj.optInt(em, 0);
            if (cnt > 0) {
                out.put(em.trim(), cnt);
            }
        }
        return out;
    }

    public static List<EveExamModels.BroadcastItem> parseBroadcastsArray(JSONArray arr) {
        List<EveExamModels.BroadcastItem> items = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                boolean isPinned = obj.optBoolean("isPinned", obj.optInt("is_pinned", 0) == 1);
                Map<String, Integer> reactions = parseReactionsMap(obj.optJSONObject("reactions"));
                String myReaction = cleanOptString(obj, "myReaction", "");
                items.add(new EveExamModels.BroadcastItem(
                        cleanOptString(obj, "id", ""),
                        cleanOptString(obj, "title", ""),
                        cleanOptString(obj, "message", ""),
                        cleanOptString(obj, "type", "announcement"),
                        obj.optLong("sentAt", 0L),
                        cleanOptString(obj, "stickerDocId", cleanOptString(obj, "sticker_doc_id", "")),
                        cleanOptString(obj, "stickerAccessHash", cleanOptString(obj, "sticker_access_hash", "")),
                        obj.optInt("stickerDcId", obj.optInt("sticker_dc_id", 0)),
                        cleanOptString(obj, "stickerEmoji", cleanOptString(obj, "sticker_emoji", "")),
                        cleanOptString(obj, "imageUrl", cleanOptString(obj, "image_url", "")),
                        cleanOptString(obj, "stickerSetId", cleanOptString(obj, "sticker_set_id", "")),
                        cleanOptString(obj, "stickerSetAccessHash", cleanOptString(obj, "sticker_set_access_hash", "")),
                        cleanOptString(obj, "stickerMimeType", cleanOptString(obj, "sticker_mime_type", "")),
                        isPinned,
                        reactions,
                        myReaction
                ));
            }
        }
        return items;
    }

    public static final class BroadcastReactionOutcome {
        public final String broadcastId;
        public final Map<String, Integer> reactions;
        public final String myReaction;

        public BroadcastReactionOutcome(String broadcastId, Map<String, Integer> reactions, String myReaction) {
            this.broadcastId = broadcastId != null ? broadcastId : "";
            this.reactions = reactions != null ? reactions : Collections.emptyMap();
            this.myReaction = myReaction != null ? myReaction : "";
        }
    }

    public void reactToBroadcast(String broadcastId, String emoji, ApiCallback<BroadcastReactionOutcome> callback) {
        if (broadcastId == null || broadcastId.trim().isEmpty() || emoji == null || emoji.trim().isEmpty()) {
            postComplete(callback, null, "Invalid reaction.");
            return;
        }
        final String targetId = broadcastId.trim();
        final String targetEmoji = emoji.trim();
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("emoji", targetEmoji);
            JSONObject root = backendClient.postJsonRoot("/api/broadcasts/" + urlEncode(targetId) + "/react", token, payload);
            JSONObject data = root.optJSONObject("data");
            Map<String, Integer> counts = data != null ? parseReactionsMap(data.optJSONObject("reactions")) : Collections.emptyMap();
            String mine = data != null ? cleanOptString(data, "myReaction", "") : "";
            postComplete(callback, new BroadcastReactionOutcome(targetId, counts, mine), "");
        });
    }

    public void loadBroadcasts(ApiCallback<List<EveExamModels.BroadcastItem>> callback) {
        withFreshToken(callback, token -> {
            JSONObject root = backendClient.getJsonRoot("/api/broadcasts?limit=50", token);
            JSONArray arr = root.optJSONArray("data");
            if (arr != null) {
                storage().saveBroadcasts(arr);
            }
            List<EveExamModels.BroadcastItem> parsed = Collections.unmodifiableList(parseBroadcastsArray(arr));
            cachedBroadcasts = parsed;
            postComplete(callback, parsed, "");
        });
    }

    public List<EveExamModels.ExamSummary> getSubExamsForParent(String parentExamId) {
        if (parentExamId == null || parentExamId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String parent = parentExamId.trim();
        EveExamModels.ExamSummary parentSummary = findExamSummary(parent);
        if (parentSummary != null && parentSummary.isHidden()) {
            return Collections.emptyList();
        }
        List<EveExamModels.ExamSummary> out = new ArrayList<>();
        for (EveExamModels.ExamSummary item : allExamSummaries) {
            if (item != null && !item.isHidden() && parent.equals(item.parentExamId.trim())) {
                out.add(item);
            }
        }
        return out;
    }

    public List<EveAdminModels.BannerItem> getCachedBanners() {
        return getCachedBannersForPlacement(EveAdminModels.BannerItem.PLACEMENT_HOME, null);
    }

    public List<EveAdminModels.BannerItem> getCachedAllBanners() {
        return cachedBanners;
    }

    public List<EveAdminModels.BannerItem> getCachedBannersForPlacement(@NonNull String placement, @Nullable String examId) {
        EveBackendClient.AppConfigResult cfg = cachedAppConfig;
        if (cfg != null) {
            if (cfg.bannersDisabled) {
                return Collections.emptyList();
            }
            if (EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement) && cfg.popupsDisabled) {
                return Collections.emptyList();
            }
        }
        long nowMs = getAuthoritativeNowMs();
        List<EveAdminModels.BannerItem> out = new ArrayList<>();
        String cleanExamId = examId != null ? examId.trim() : "";
        for (EveAdminModels.BannerItem b : cachedBanners) {
            if (b == null || !b.isEligibleNow(nowMs)) continue;
            if (!placement.equalsIgnoreCase(b.placement)) continue;
            if (EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(placement)) {
                if (!b.targetExamId.isEmpty() && !cleanExamId.isEmpty() && !b.targetExamId.equals(cleanExamId)) {
                    continue;
                }
            }
            out.add(b);
        }
        return out;
    }

    public long getAuthoritativeNowMs() {
        EveBackendClient.AppConfigResult cfg = cachedAppConfig;
        return cfg != null ? cfg.getAuthoritativeNowMs() : System.currentTimeMillis();
    }

    public boolean areBannersDisabled() {
        EveBackendClient.AppConfigResult cfg = cachedAppConfig;
        return cfg != null && cfg.bannersDisabled;
    }

    public boolean arePopupsDisabled() {
        EveBackendClient.AppConfigResult cfg = cachedAppConfig;
        return cfg != null && cfg.popupsDisabled;
    }

    public void loadActiveBanners(ApiCallback<List<EveAdminModels.BannerItem>> callback) {
        loadActiveBanners(false, callback);
    }

    public void loadActiveBanners(boolean forceRefresh, ApiCallback<List<EveAdminModels.BannerItem>> callback) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && lastBannersSuccessMs > 0L
                && (now - lastBannersSuccessMs) < STARTUP_FRESHNESS_TTL_MS) {
            postComplete(callback, getCachedBanners(), "");
            return;
        }
        synchronized (bannersLock) {
            if (callback != null) {
                bannersWaiters.add(callback);
            }
            if (bannersInFlight) {
                return;
            }
            bannersInFlight = true;
        }
        ioExecutor.execute(() -> {
            List<EveAdminModels.BannerItem> result;
            String errMsg = "";
            try {
                String token = "";
                try {
                    token = EveAuthManager.getInstance().getCachedStudentTokenSync(UserConfig.selectedAccount);
                } catch (Throwable ignored) {}
                JSONObject root = (!TextUtils.isEmpty(token) && backendClient != null)
                        ? backendClient.getOptionalJsonRoot("/api/banners?placement=all", token)
                        : backendGateway.getPublicJsonRoot("/api/banners?placement=all");
                JSONArray rawArr = root.optJSONArray("data");
                if (rawArr != null) {
                    storage().saveBanners(rawArr);
                }
                List<EveAdminModels.BannerItem> parsed = EveAdminModels.BannerItem.parseList(rawArr);
                List<EveAdminModels.BannerItem> activeOnly = new ArrayList<>();
                for (EveAdminModels.BannerItem b : parsed) {
                    if (b != null && b.active) {
                        activeOnly.add(b);
                    }
                }
                cachedBanners = Collections.unmodifiableList(activeOnly);
                lastBannersSuccessMs = System.currentTimeMillis();
                result = getCachedBanners();
            } catch (Throwable t) {
                result = getCachedBanners();
                errMsg = t.getMessage() != null ? t.getMessage() : "Unable to load banners.";
            }
            List<ApiCallback<List<EveAdminModels.BannerItem>>> callbacks;
            synchronized (bannersLock) {
                callbacks = new ArrayList<>(bannersWaiters);
                bannersWaiters.clear();
                bannersInFlight = false;
            }
            for (ApiCallback<List<EveAdminModels.BannerItem>> cb : callbacks) {
                postComplete(cb, result, errMsg);
            }
        });
    }

    public void trackBannerSessionBatch(
            @NonNull String batchId,
            @NonNull JSONArray events,
            @Nullable ApiCallback<Boolean> callback) {
        if (batchId.trim().isEmpty() || events.length() == 0) {
            postComplete(callback, false, "");
            return;
        }
        if (EveAdminConfig.isAdminAvailable() || backendClient == null) {
            postComplete(callback, false, "");
            return;
        }
        asyncTokenProvider.resolveToken((token, tokenErr) -> {
            if (TextUtils.isEmpty(token)) {
                postComplete(callback, false, tokenErr != null ? tokenErr : "");
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    JSONObject body = new JSONObject();
                    body.put("batchId", batchId);
                    body.put("events", events);
                    backendClient.postJsonRoot("/api/banners/track", token, body);
                    postComplete(callback, true, "");
                } catch (Throwable t) {
                    postComplete(callback, false, t.getMessage() != null ? t.getMessage() : "Track failed");
                }
            });
        });
    }

    public List<EvePollModel> getCachedActivePolls() {
        JSONArray arr = storage().loadPollsJson();
        if (arr.length() == 0) return Collections.emptyList();
        try {
            return parsePollsFromArray(arr, null);
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getCachedActivePolls parse failed", t);
            return Collections.emptyList();
        }
    }

    private List<EvePollModel> parsePollsFromArray(JSONArray arr, String optionalTokenForLegacyFallback) {
        List<EvePollModel> activePolls = new ArrayList<>();
        long nowMs = System.currentTimeMillis();
        if (arr == null) return activePolls;
        List<Integer> needsFallbackIndices = new ArrayList<>();
        List<String> needsFallbackPollIds = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            boolean active = o.optBoolean("active", o.optBoolean("isActive", true));
            long endsAt = o.optLong("endsAt", 0L);
            if (!active || (endsAt > 0L && nowMs > endsAt)) {
                continue;
            }
            String id = o.optString("id", "");
            String question = o.optString("question", "");
            List<String> opts = new ArrayList<>();
            JSONArray optArr = o.optJSONArray("options");
            if (optArr != null) {
                for (int j = 0; j < optArr.length(); j++) {
                    String opt = optArr.optString(j, "").trim();
                    if (!opt.isEmpty()) opts.add(opt);
                }
            }
            if (id.isEmpty() || question.isEmpty() || opts.size() < 2) {
                continue;
            }
            Map<Integer, Integer> counts = new HashMap<>();
            int sumVotes = 0;
            JSONObject vc = o.optJSONObject("voteCounts");
            if (vc != null) {
                for (int j = 0; j < opts.size(); j++) {
                    int count = Math.max(0, vc.optInt(String.valueOf(j), 0));
                    counts.put(j, count);
                    sumVotes += count;
                }
            }
            Integer myVote = null;
            if (o.has("userVote")) {
                if (!o.isNull("userVote")) {
                    myVote = o.optInt("userVote");
                }
            } else if (optionalTokenForLegacyFallback != null && !optionalTokenForLegacyFallback.isEmpty()) {
                needsFallbackIndices.add(activePolls.size());
                needsFallbackPollIds.add(id);
            }
            boolean isQuiz = o.optBoolean("isQuiz", o.optInt("is_quiz", 1) == 1);
            int correctOptionIndex = (o.has("correctOptionIndex") && !o.isNull("correctOptionIndex"))
                    ? o.optInt("correctOptionIndex", -1)
                    : (o.has("correct_option_index") && !o.isNull("correct_option_index") ? o.optInt("correct_option_index", -1) : -1);
            Boolean isCorrect = (o.has("isCorrect") && !o.isNull("isCorrect")) ? Boolean.valueOf(o.optBoolean("isCorrect")) : null;
            String explanation = cleanOptString(o, "explanation", "");
            activePolls.add(new EvePollModel(
                    id,
                    question,
                    opts,
                    counts,
                    sumVotes,
                    true,
                    o.optLong("createdAt", 0L),
                    endsAt,
                    o.optString("createdBy", ""),
                    myVote,
                    isQuiz,
                    correctOptionIndex,
                    isCorrect,
                    explanation
            ));
        }
        // Only run concurrent vote fallback if an older Worker version did not embed userVote.
        if (!needsFallbackPollIds.isEmpty() && optionalTokenForLegacyFallback != null) {
            List<Future<Integer>> futures = new ArrayList<>(needsFallbackPollIds.size());
            for (String pid : needsFallbackPollIds) {
                futures.add(legacyVoteExecutor.submit(() -> {
                    try {
                        JSONObject voteRoot = backendClient.getJsonRoot("/api/polls/" + urlEncode(pid) + "/vote", optionalTokenForLegacyFallback);
                        JSONObject voteData = voteRoot.optJSONObject("data");
                        return (voteData != null && !voteData.isNull("optionIndex")) ? voteData.optInt("optionIndex") : null;
                    } catch (Exception e) {
                        EveErrorReporter.report("EveExamRepository", "legacy poll vote fetch failed for " + pid, e);
                        return null;
                    }
                }));
            }
            for (int k = 0; k < needsFallbackIndices.size(); k++) {
                try {
                    Integer v = futures.get(k).get();
                    if (v != null) {
                        EvePollModel prev = activePolls.get(needsFallbackIndices.get(k));
                        activePolls.set(needsFallbackIndices.get(k), new EvePollModel(
                                prev.id, prev.question, prev.options, prev.voteCounts, prev.totalVotes,
                                prev.active, prev.createdAt, prev.endsAt, prev.createdBy, v));
                    }
                } catch (Exception e) {
                    EveErrorReporter.report("EveExamRepository", "legacy poll vote future failed", e);
                }
            }
        }
        return activePolls;
    }

    public void loadActivePolls(ApiCallback<List<EvePollModel>> callback) {
        withFreshToken(callback, token -> {
            JSONObject root = backendClient.getJsonRoot("/api/polls", token);
            JSONArray arr = root.optJSONArray("data");
            if (arr != null) {
                storage().savePolls(arr);
            }
            List<EvePollModel> activePolls = Collections.unmodifiableList(parsePollsFromArray(arr, token));
            cachedActivePolls = activePolls;
            postComplete(callback, activePolls, "");
        });
    }

    public EveBackendClient.AppConfigResult getCachedAppConfig() {
        return cachedAppConfig;
    }

    public void updateCachedAppConfig(@Nullable JSONObject rawConfigJson) {
        if (rawConfigJson == null) {
            return;
        }
        try {
            EveBackendClient.AppConfigResult parsed = EveBackendClient.AppConfigResult.fromJson(rawConfigJson);
            cachedAppConfig = parsed;
            lastAppConfigSuccessMs = System.currentTimeMillis();
            storage().saveKvCache(EveStorage.KV_APP_CONFIG, parsed.toJson().toString(), false);
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "updateCachedAppConfig failed", t);
        }
    }

    public void applyMaintenanceSignal(@Nullable EveBackendClient.MaintenanceSignal signal) {
        if (signal == null) {
            return;
        }
        EveBackendClient.AppConfigResult updated =
                EveBackendClient.AppConfigResult.withMaintenanceSignal(cachedAppConfig, signal);
        cachedAppConfig = updated;
        lastAppConfigSuccessMs = 0L;
        try {
            storage().saveKvCache(EveStorage.KV_APP_CONFIG, updated.toJson().toString(), false);
        } catch (Throwable ignored) {
        }
    }

    public static boolean isCachedMaintenanceExpired(@Nullable EveBackendClient.AppConfigResult cfg) {
        if (cfg == null || !cfg.maintenanceMode || cfg.maintenanceEndAt <= 0L || cfg.serverTime <= 0L) {
            return false;
        }
        return cfg.getAuthoritativeNowMs(android.os.SystemClock.elapsedRealtime()) >= cfg.maintenanceEndAt;
    }

    public void fetchAppConfig(ApiCallback<EveBackendClient.AppConfigResult> callback) {
        fetchAppConfig(false, callback);
    }

    public void fetchAppConfig(boolean forceRefresh, ApiCallback<EveBackendClient.AppConfigResult> callback) {
        fetchAppConfigInternal(forceRefresh, true, callback);
    }

    private void fetchAppConfigInternal(
            boolean forceRefresh,
            boolean postCallbackOnMainThread,
            ApiCallback<EveBackendClient.AppConfigResult> callback) {
        EveBackendClient.AppConfigResult cached = cachedAppConfig;
        long now = System.currentTimeMillis();
        boolean countdownExpired = isCachedMaintenanceExpired(cached);
        if (!forceRefresh && !countdownExpired && cached != null && lastAppConfigSuccessMs > 0L
                && (now - lastAppConfigSuccessMs) < STARTUP_FRESHNESS_TTL_MS) {
            if (callback != null) {
                if (postCallbackOnMainThread) {
                    postComplete(callback, cached, "");
                } else {
                    callback.onComplete(cached, "");
                }
            }
            return;
        }
        synchronized (appConfigLock) {
            if (callback != null) {
                if (postCallbackOnMainThread) {
                    appConfigWaiters.add(callback);
                } else {
                    appConfigWorkerWaiters.add(callback);
                }
            }
            if (appConfigInFlight) {
                return;
            }
            appConfigInFlight = true;
        }
        ioExecutor.execute(() -> {
            EveBackendClient.AppConfigResult result = null;
            String errMsg = "";
            try {
                EveBackendClient.AppConfigResult cfg = backendGateway.fetchPublicAppConfig();
                cachedAppConfig = cfg;
                if (cfg != null) {
                    if (!cfg.maintenanceMode) {
                        EveBackendClient.clearLastMaintenanceSignal();
                    }
                    lastAppConfigSuccessMs = System.currentTimeMillis();
                    storage().saveKvCache(EveStorage.KV_APP_CONFIG, cfg.toJson().toString(), false);
                    mainHandler.post(() -> EveBannerPopupController.getInstance().onKillSwitchesUpdated(cfg.bannersDisabled, cfg.popupsDisabled));
                }
                result = cfg;
            } catch (Throwable t) {
                result = cachedAppConfig;
                errMsg = t.getMessage() != null ? t.getMessage() : "Could not check server status.";
            }
            List<ApiCallback<EveBackendClient.AppConfigResult>> mainCallbacks;
            List<ApiCallback<EveBackendClient.AppConfigResult>> workerCallbacks;
            synchronized (appConfigLock) {
                mainCallbacks = new ArrayList<>(appConfigWaiters);
                workerCallbacks = new ArrayList<>(appConfigWorkerWaiters);
                appConfigWaiters.clear();
                appConfigWorkerWaiters.clear();
                appConfigInFlight = false;
            }
            for (ApiCallback<EveBackendClient.AppConfigResult> cb : workerCallbacks) {
                try {
                    cb.onComplete(result, errMsg);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveExamRepository", "worker appConfig callback failed", t);
                }
            }
            for (ApiCallback<EveBackendClient.AppConfigResult> cb : mainCallbacks) {
                postComplete(cb, result, errMsg);
            }
        });
    }

    public long getLastSeenAnnouncementMs() {
        long cachedSeen = lastSeenAnnouncementMsCache;
        if (cachedSeen >= 0L) {
            return cachedSeen;
        }
        try {
            String raw = storage().loadKvCache(EveStorage.KV_LAST_SEEN_ANNOUNCEMENT_MS);
            long val = !raw.isEmpty() ? Long.parseLong(raw) : 0L;
            lastSeenAnnouncementMsCache = val;
            return val;
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getLastSeenAnnouncementMs failed", t);
            return 0L;
        }
    }

    public void markAllAnnouncementsSeen(long latestTimestampMs) {
        long ts = Math.max(getLastSeenAnnouncementMs(), Math.max(System.currentTimeMillis(), latestTimestampMs));
        lastSeenAnnouncementMsCache = ts;
        try {
            storage().saveKvCache(EveStorage.KV_LAST_SEEN_ANNOUNCEMENT_MS, String.valueOf(ts), true);
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "markAllAnnouncementsSeen failed", t);
        }
        AnnouncementChannelSummary prev = cachedChannelSummary;
        if (prev != null) {
            cachedChannelSummary = new AnnouncementChannelSummary(
                    prev.channelName, prev.channelAvatarUrl, prev.latestPreview,
                    prev.latestTimestampSec, Math.max(prev.latestTimestampMs, ts), 0, prev.channelAvatarEmoji);
        }
    }

    public AnnouncementChannelSummary getCachedAnnouncementChannelSummary() {
        return cachedChannelSummary;
    }

    public void loadAnnouncementChannelSummary(ApiCallback<AnnouncementChannelSummary> callback) {
        loadAnnouncementChannelSummary(false, callback);
    }

    public void loadAnnouncementChannelSummary(boolean forceRefresh, ApiCallback<AnnouncementChannelSummary> callback) {
        AnnouncementChannelSummary cachedSummary = cachedChannelSummary;
        long now = System.currentTimeMillis();
        if (!forceRefresh && cachedSummary != null && lastChannelSummarySuccessMs > 0L
                && (now - lastChannelSummarySuccessMs) < STARTUP_FRESHNESS_TTL_MS) {
            postComplete(callback, cachedSummary, "");
            return;
        }
        synchronized (channelSummaryLock) {
            if (callback != null) {
                channelSummaryWaiters.add(callback);
            }
            if (channelSummaryInFlight) {
                return;
            }
            channelSummaryInFlight = true;
        }

        final AtomicInteger remaining = new AtomicInteger(3);
        final AtomicReference<EveBackendClient.AppConfigResult> cfgRef = new AtomicReference<>(cachedAppConfig);
        final AtomicReference<List<EveExamModels.BroadcastItem>> bcRef = new AtomicReference<>(cachedBroadcasts);
        final AtomicReference<List<EvePollModel>> pollsRef = new AtomicReference<>(cachedActivePolls);
        final AtomicReference<String> errorRef = new AtomicReference<>("");

        final Runnable onBranchDone = () -> {
            if (remaining.decrementAndGet() != 0) {
                return;
            }
            long lastSeenMs = getLastSeenAnnouncementMs();
            AnnouncementChannelSummary summary = buildChannelSummary(
                    cfgRef.get(), bcRef.get(), pollsRef.get(), lastSeenMs);
            cachedChannelSummary = summary;
            if (errorRef.get().isEmpty()) {
                lastChannelSummarySuccessMs = System.currentTimeMillis();
            }
            List<ApiCallback<AnnouncementChannelSummary>> waiters;
            synchronized (channelSummaryLock) {
                waiters = new ArrayList<>(channelSummaryWaiters);
                channelSummaryWaiters.clear();
                channelSummaryInFlight = false;
            }
            for (ApiCallback<AnnouncementChannelSummary> waiter : waiters) {
                postComplete(waiter, summary, errorRef.get());
            }
        };

        fetchAppConfigInternal(forceRefresh, false, (cfg, err) -> {
            if (cfg != null) {
                cfgRef.set(cfg);
            } else if (err != null && !err.isEmpty()) {
                errorRef.compareAndSet("", err);
            }
            fanoutExecutor.execute(onBranchDone);
        });

        asyncTokenProvider.resolveToken((token, tokenErr) -> {
            String authToken = token != null ? token.trim() : "";
            if (authToken.isEmpty()) {
                fanoutExecutor.execute(() -> {
                    if (bcRef.get().isEmpty()) {
                        List<EveExamModels.BroadcastItem> diskBcs = getCachedBroadcasts();
                        if (!diskBcs.isEmpty()) {
                            cachedBroadcasts = Collections.unmodifiableList(diskBcs);
                            bcRef.set(cachedBroadcasts);
                        }
                    }
                    onBranchDone.run();
                });
                fanoutExecutor.execute(() -> {
                    if (pollsRef.get().isEmpty()) {
                        List<EvePollModel> diskPolls = getCachedActivePolls();
                        if (!diskPolls.isEmpty()) {
                            cachedActivePolls = Collections.unmodifiableList(diskPolls);
                            pollsRef.set(cachedActivePolls);
                        }
                    }
                    onBranchDone.run();
                });
                return;
            }

            fanoutExecutor.execute(() -> {
                try {
                    JSONObject bcRoot = backendGateway.getJsonRoot("/api/broadcasts?limit=50", authToken);
                    JSONArray bcArr = bcRoot.optJSONArray("data");
                    if (bcArr != null) {
                        storage().saveBroadcasts(bcArr);
                    }
                    List<EveExamModels.BroadcastItem> parsed = Collections.unmodifiableList(parseBroadcastsArray(bcArr));
                    cachedBroadcasts = parsed;
                    bcRef.set(parsed);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveExamRepository", "loadAnnouncementsSummary broadcasts failed", t);
                    if (bcRef.get().isEmpty()) {
                        List<EveExamModels.BroadcastItem> fallback = getCachedBroadcasts();
                        if (!fallback.isEmpty()) {
                            cachedBroadcasts = Collections.unmodifiableList(fallback);
                            bcRef.set(cachedBroadcasts);
                        }
                    }
                } finally {
                    onBranchDone.run();
                }
            });

            fanoutExecutor.execute(() -> {
                try {
                    JSONObject pRoot = backendGateway.getJsonRoot("/api/polls", authToken);
                    JSONArray pArr = pRoot.optJSONArray("data");
                    if (pArr != null) {
                        storage().savePolls(pArr);
                    }
                    List<EvePollModel> parsed = Collections.unmodifiableList(parsePollsFromArray(pArr, authToken));
                    cachedActivePolls = parsed;
                    pollsRef.set(parsed);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveExamRepository", "loadAnnouncementsSummary polls failed", t);
                    if (pollsRef.get().isEmpty()) {
                        List<EvePollModel> fallback = getCachedActivePolls();
                        if (!fallback.isEmpty()) {
                            cachedActivePolls = Collections.unmodifiableList(fallback);
                            pollsRef.set(cachedActivePolls);
                        }
                    }
                } finally {
                    onBranchDone.run();
                }
            });
        });
    }

    private static AnnouncementChannelSummary buildChannelSummary(
            EveBackendClient.AppConfigResult cfg,
            List<EveExamModels.BroadcastItem> broadcasts,
            List<EvePollModel> polls,
            long lastSeenMs) {
        String name = cfg != null ? cfg.announcementChannelName : "Announcements";
        String avatarUrl = cfg != null ? cfg.announcementChannelAvatarUrl : "";
        String avatarEmoji = cfg != null ? cfg.announcementChannelAvatarEmoji : "";
        String preview = "Broadcasts & live polls";
        long latestMs = 0L;
        int unread = 0;

        if (broadcasts != null) {
            for (EveExamModels.BroadcastItem b : broadcasts) {
                if (b == null) continue;
                if (b.sentAtMs > latestMs) {
                    latestMs = b.sentAtMs;
                    preview = !b.message.trim().isEmpty()
                            ? (b.title + ": " + b.message.trim())
                            : b.title;
                }
                if (b.sentAtMs > lastSeenMs) {
                    unread++;
                }
            }
        }
        if (polls != null) {
            for (EvePollModel p : polls) {
                if (p == null) continue;
                if (p.createdAt > latestMs) {
                    latestMs = p.createdAt;
                    preview = "Poll: " + p.question;
                }
                if (p.createdAt > lastSeenMs) {
                    unread++;
                }
            }
        }
        int tsSec = latestMs > 0L ? (int) (latestMs / 1000L) : 0;
        return new AnnouncementChannelSummary(name, avatarUrl, preview, tsSec, latestMs, unread, avatarEmoji);
    }

    public void fetchMyPollVote(String pollId, ApiCallback<Integer> callback) {
        if (pollId == null || pollId.trim().isEmpty()) {
            postComplete(callback, null, "Invalid poll ID.");
            return;
        }
        withFreshToken(callback, token -> {
            JSONObject root = backendClient.getJsonRoot("/api/polls/" + urlEncode(pollId.trim()) + "/vote", token);
            JSONObject data = root.optJSONObject("data");
            Integer optionIndex = (data != null && !data.isNull("optionIndex")) ? data.optInt("optionIndex") : null;
            postComplete(callback, optionIndex, "");
        });
    }

    public static final class QuizVoteOutcome {
        public final boolean isQuiz;
        public final int correctOptionIndex;
        public final Boolean isCorrect;
        public final String explanation;

        public QuizVoteOutcome(boolean isQuiz, int correctOptionIndex, Boolean isCorrect, String explanation) {
            this.isQuiz = isQuiz;
            this.correctOptionIndex = correctOptionIndex;
            this.isCorrect = isCorrect;
            this.explanation = explanation != null ? explanation : "";
        }
    }

    public void submitPollVote(String pollId, int optionIndex, ApiCallback<Boolean> callback) {
        submitQuizVote(pollId, optionIndex, (outcome, err) -> {
            if (callback != null) {
                callback.onComplete(outcome != null, err);
            }
        });
    }

    public void submitQuizVote(String pollId, int optionIndex, ApiCallback<QuizVoteOutcome> callback) {
        if (pollId == null || pollId.trim().isEmpty() || optionIndex < 0) {
            postComplete(callback, null, "Invalid quiz vote.");
            return;
        }
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("optionIndex", optionIndex);
            JSONObject root = backendClient.postJsonRoot("/api/polls/" + urlEncode(pollId.trim()) + "/vote", token, payload);
            cachedActivePolls = Collections.emptyList();
            storage().clearPolls();
            storage().clearSyncVersion();
            lastChannelSummarySuccessMs = 0L;
            JSONObject data = root != null ? root.optJSONObject("data") : null;
            boolean isQuiz = data == null || data.optBoolean("isQuiz", true);
            int correctIdx = (data != null && data.has("correctOptionIndex") && !data.isNull("correctOptionIndex"))
                    ? data.optInt("correctOptionIndex", -1)
                    : -1;
            Boolean isCorrect = (data != null && data.has("isCorrect") && !data.isNull("isCorrect"))
                    ? Boolean.valueOf(data.optBoolean("isCorrect"))
                    : null;
            String explanation = data != null ? cleanOptString(data, "explanation", "") : "";
            postComplete(callback, new QuizVoteOutcome(isQuiz, correctIdx, isCorrect, explanation), "");
        });
    }

    private <T> void withFreshToken(ApiCallback<T> callback, TokenTask task) {
        withFreshTokenInternal(callback, task, true);
    }

    private void resolveTokenForAccount(int account, boolean forceRefresh, ApiCallback<String> callback) {
        if (hasCustomTokenProvider) {
            asyncTokenProvider.resolveToken(callback);
            return;
        }
        try {
            EveAuthManager.getInstance().ensureStudentToken(account, forceRefresh, (token, errorMessage) -> {
                if (callback != null) {
                    callback.onComplete(token, errorMessage != null ? errorMessage : "");
                }
            });
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "resolveTokenForAccount failed", t);
            if (callback != null) {
                callback.onComplete(null, "");
            }
        }
    }

    private <T> void withFreshTokenInternal(ApiCallback<T> callback, TokenTask task, boolean allowRetryOn401) {
        final int account = org.telegram.messenger.UserConfig.selectedAccount;
        final String ownerUid = resolveOwnerUidForAccount(account);
        withFreshTokenInternal(account, ownerUid, callback, task, allowRetryOn401);
    }

    private <T> void withFreshTokenInternal(
            int account,
            @NonNull String expectedOwnerUid,
            ApiCallback<T> callback,
            TokenTask task,
            boolean allowRetryOn401) {
        resolveTokenForAccount(account, !allowRetryOn401, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                String msg = (errorMessage != null && !errorMessage.trim().isEmpty())
                        ? errorMessage
                        : "Could not verify EVE Cloud session.";
                postComplete(callback, null, msg);
                return;
            }
            if (!expectedOwnerUid.isEmpty() && !isSameAccountAndOwner(account, expectedOwnerUid)) {
                postComplete(callback, null, "Account changed during authentication. Please retry.");
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    task.execute(token);
                } catch (EveBackendClient.BackendException be) {
                    if (be.unauthorized && allowRetryOn401) {
                        if (!expectedOwnerUid.isEmpty() && !isSameAccountAndOwner(account, expectedOwnerUid)) {
                            postComplete(callback, null, "Account changed. Sign in as the original student to continue.");
                            return;
                        }
                        withFreshTokenInternal(account, expectedOwnerUid, callback, task, false);
                        return;
                    }
                    String msg = be.getMessage() != null && !be.getMessage().trim().isEmpty()
                            ? be.getMessage()
                            : "Request to EVE Cloud failed.";
                    postComplete(callback, null, msg);
                } catch (Throwable t) {
                    String msg = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                            ? t.getMessage()
                            : "Request to EVE Cloud failed.";
                    postComplete(callback, null, msg);
                }
            });
        });
    }

    private <T> void postComplete(ApiCallback<T> callback, T data, String error) {
        if (callback == null) {
            return;
        }
        mainHandler.post(() -> callback.onComplete(data, error != null ? error : ""));
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return value;
        }
    }

    public static final class ResolvedDuration {
        public final int baseTimeLimitMinutes;
        public final int effectiveTimeLimitMinutes;
        public final int effectiveTimeLimitSeconds;
        public final boolean hasEffectiveTimeLimit;

        public ResolvedDuration(
                int baseTimeLimitMinutes,
                int effectiveTimeLimitMinutes,
                int effectiveTimeLimitSeconds,
                boolean hasEffectiveTimeLimit) {
            this.baseTimeLimitMinutes = Math.max(0, baseTimeLimitMinutes);
            this.effectiveTimeLimitMinutes = Math.max(0, effectiveTimeLimitMinutes);
            this.effectiveTimeLimitSeconds = Math.max(0, effectiveTimeLimitSeconds);
            this.hasEffectiveTimeLimit = hasEffectiveTimeLimit;
        }
    }

    @Nullable
    private static Boolean readStrictJsonBoolean(@NonNull JSONObject obj, @NonNull String key) {
        if (!obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (d == 1.0) return Boolean.TRUE;
            if (d == 0.0) return Boolean.FALSE;
        }
        throw new IllegalArgumentException(key + " must be a boolean");
    }

    @Nullable
    private static Integer readStrictJsonInt(@NonNull JSONObject obj, @NonNull String key) {
        if (!obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || Math.rint(d) != d || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(key + " must be an integer");
            }
            return (int) d;
        }
        if (raw instanceof String) {
            String t = ((String) raw).trim();
            if (t.isEmpty()) return null;
            if (!t.matches("-?\\d+")) {
                throw new IllegalArgumentException(key + " must be an integer");
            }
            return Integer.parseInt(t);
        }
        throw new IllegalArgumentException(key + " must be an integer");
    }

    @Nullable
    private static Double readStrictJsonDouble(@NonNull JSONObject obj, @NonNull String key) {
        if (!obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException(key + " must be a finite number");
            }
            return d;
        }
        if (raw instanceof String) {
            String t = ((String) raw).trim();
            if (t.isEmpty()) return null;
            try {
                double d = Double.parseDouble(t);
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new IllegalArgumentException(key + " must be a finite number");
                }
                return d;
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException(key + " must be a finite number");
            }
        }
        throw new IllegalArgumentException(key + " must be a finite number");
    }

    private static boolean ratiosClose(int n1, int d1, String text) {
        if (text == null || text.trim().isEmpty() || d1 <= 0) {
            return true;
        }
        String t = text.trim().toLowerCase(java.util.Locale.US);
        if ("none".equals(t)) {
            return n1 == 0;
        }
        try {
            double parsed;
            if (t.contains("/")) {
                String[] parts = t.split("/");
                if (parts.length != 2) return false;
                double pn = Double.parseDouble(parts[0].trim());
                double pd = Double.parseDouble(parts[1].trim());
                if (pd <= 0.0 || pn < 0.0) return false;
                parsed = pn / pd;
            } else {
                parsed = Double.parseDouble(t);
                if (parsed < 0.0) return false;
            }
            return Math.abs(((double) n1 / (double) d1) - parsed) <= 0.002;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Nullable
    private static int[] parseRatioFromText(@Nullable String text, boolean allowZero) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        String t = text.trim().toLowerCase(java.util.Locale.US);
        if ("none".equals(t)) {
            return allowZero ? new int[] { 0, 1 } : null;
        }
        try {
            if (t.contains("/")) {
                String[] parts = t.split("/");
                if (parts.length != 2) return null;
                int n = Integer.parseInt(parts[0].trim());
                int d = Integer.parseInt(parts[1].trim());
                if (d <= 0 || n < (allowZero ? 0 : 1)) return null;
                return new int[] { n, d };
            }
            double val = Double.parseDouble(t);
            if (Double.isNaN(val) || Double.isInfinite(val) || val < (allowZero ? 0.0 : Double.MIN_VALUE)) {
                return null;
            }
            if (Math.abs(val) < 1e-12) {
                return allowZero ? new int[] { 0, 1 } : null;
            }
            int den = 1000;
            int num = (int) Math.round(val * den);
            int g = gcdInt(Math.abs(num), den);
            return new int[] { num / g, den / g };
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int gcdInt(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return a == 0 ? 1 : a;
    }

    private static String formatRatioText(int num, int den) {
        if (num == 0) return "0";
        return den == 1 ? String.valueOf(num) : (num + "/" + den);
    }

    /**
     * Parses a server-supplied markingRules / markingRulesSnapshot JSON object strictly,
     * preserving presence of explicit false, numeric 0, textual "0", and flagging malformed
     * or conflicting fields instead of silently falling back to permissive scoring.
     */
    @Nullable
    public static EveExamModels.EffectiveMarkingRules parseEffectiveMarkingRules(@Nullable JSONObject mr) {
        if (mr == null) {
            return null;
        }
        boolean malformed = false;
        StringBuilder err = new StringBuilder();

        int qCount = 0;
        boolean hasQCount = false;
        try {
            Integer v = readStrictJsonInt(mr, "questionCount");
            if (v != null) {
                if (v < 1 || v > 500) {
                    malformed = true;
                    appendError(err, "Invalid questionCount");
                } else {
                    qCount = v;
                    hasQCount = true;
                }
            }
        } catch (IllegalArgumentException ex) {
            malformed = true;
            appendError(err, ex.getMessage());
        }

        double totalMarks = 0.0;
        boolean hasTotalMarks = false;
        try {
            Double v = readStrictJsonDouble(mr, "totalMarks");
            if (v != null) {
                if (v <= 0.0 || v > 100000.0) {
                    malformed = true;
                    appendError(err, "Invalid totalMarks");
                } else {
                    totalMarks = v;
                    hasTotalMarks = true;
                }
            }
        } catch (IllegalArgumentException ex) {
            malformed = true;
            appendError(err, ex.getMessage());
        }

        int mpqNum = 1, mpqDen = 1;
        boolean hasMpq = false;
        try {
            Integer n = readStrictJsonInt(mr, "marksPerQuestionNum");
            Integer d = readStrictJsonInt(mr, "marksPerQuestionDen");
            if (n != null || d != null) {
                if (n == null || d == null || n <= 0 || d <= 0) {
                    malformed = true;
                    appendError(err, "Invalid marksPerQuestion rational");
                } else {
                    mpqNum = n;
                    mpqDen = d;
                    hasMpq = true;
                }
            } else if (mr.has("marksPerQuestion") && !mr.isNull("marksPerQuestion")) {
                Object raw = mr.opt("marksPerQuestion");
                int[] parsed = parseRatioFromText(String.valueOf(raw), false);
                if (parsed == null) {
                    malformed = true;
                    appendError(err, "Invalid marksPerQuestion");
                } else {
                    mpqNum = parsed[0];
                    mpqDen = parsed[1];
                    hasMpq = true;
                }
            }
        } catch (IllegalArgumentException ex) {
            malformed = true;
            appendError(err, ex.getMessage());
        }

        int[] wrong = parsePenaltyFamily(mr, "wrongPenalty", "wrongPenaltyNum", "wrongPenaltyDen", "wrongPenaltyText", "wrongPenalty", err);
        boolean hasWrong = wrong != null && wrong[2] == 1;
        if (wrong != null && wrong[2] == -1) malformed = true;
        int wrongNum = hasWrong ? wrong[0] : 0;
        int wrongDen = hasWrong ? wrong[1] : 1;
        String wrongText = hasWrong ? resolvePenaltyLabel(mr, "wrongPenaltyText", "wrongPenalty", wrongNum, wrongDen) : "0";

        int[] explicitE = parsePenaltyFamily(mr, "explicitEPenalty", "explicitEPenaltyNum", "explicitEPenaltyDen", "explicitEPenaltyText", "explicitEPenalty", err);
        boolean hasExplicitE = explicitE != null && explicitE[2] == 1;
        if (explicitE != null && explicitE[2] == -1) malformed = true;
        int explicitENum = hasExplicitE ? explicitE[0] : 0;
        int explicitEDen = hasExplicitE ? explicitE[1] : 1;
        String explicitEText = hasExplicitE ? resolvePenaltyLabel(mr, "explicitEPenaltyText", "explicitEPenalty", explicitENum, explicitEDen) : "0";

        int[] blank = parsePenaltyFamily(mr, "blankPenalty", "blankPenaltyNum", "blankPenaltyDen", "blankPenaltyText", "blankPenalty", err);
        boolean hasBlank = blank != null && blank[2] == 1;
        if (blank != null && blank[2] == -1) malformed = true;
        int blankNum = hasBlank ? blank[0] : 0;
        int blankDen = hasBlank ? blank[1] : 1;
        String blankText = hasBlank ? resolvePenaltyLabel(mr, "blankPenaltyText", "blankPenalty", blankNum, blankDen) : "0";

        boolean omrEnabled = false;
        boolean hasOmr = false;
        try {
            Boolean v = readStrictJsonBoolean(mr, "omrFifthOptionEnabled");
            if (v != null) {
                omrEnabled = v;
                hasOmr = true;
            }
        } catch (IllegalArgumentException ex) {
            malformed = true;
            appendError(err, ex.getMessage());
        }

        int extraMinE = 0;
        boolean hasExtraMinE = false;
        try {
            Integer v = readStrictJsonInt(mr, "extraMinutesForE");
            if (v != null) {
                if (v < 0 || v > 60) {
                    malformed = true;
                    appendError(err, "Invalid extraMinutesForE");
                } else {
                    extraMinE = v;
                    hasExtraMinE = true;
                }
            }
        } catch (IllegalArgumentException ex) {
            malformed = true;
            appendError(err, ex.getMessage());
        }

        double dqPct = 10.0;
        boolean hasDqPct = false;
        try {
            Double v = readStrictJsonDouble(mr, "disqualifyBlankPct");
            if (v != null) {
                if (v < 1.0 || v > 100.0) {
                    malformed = true;
                    appendError(err, "Invalid disqualifyBlankPct");
                } else {
                    dqPct = v;
                    hasDqPct = true;
                }
            }
        } catch (IllegalArgumentException ex) {
            malformed = true;
            appendError(err, ex.getMessage());
        }

        return new EveExamModels.EffectiveMarkingRules(
                true, malformed, err.toString(),
                qCount, hasQCount,
                totalMarks, hasTotalMarks,
                mpqNum, mpqDen, hasMpq,
                wrongNum, wrongDen, wrongText, hasWrong,
                explicitENum, explicitEDen, explicitEText, hasExplicitE,
                blankNum, blankDen, blankText, hasBlank,
                omrEnabled, hasOmr,
                extraMinE, hasExtraMinE,
                dqPct, hasDqPct);
    }

    /** Returns {num, den, status} where status: 0=absent, 1=valid, -1=malformed. */
    private static int[] parsePenaltyFamily(
            @NonNull JSONObject mr,
            @NonNull String label,
            @NonNull String numKey,
            @NonNull String denKey,
            @NonNull String textKey,
            @NonNull String valueKey,
            @NonNull StringBuilder err) {
        try {
            Integer n = readStrictJsonInt(mr, numKey);
            Integer d = readStrictJsonInt(mr, denKey);
            String rawText = null;
            if (mr.has(textKey) && !mr.isNull(textKey)) {
                Object raw = mr.opt(textKey);
                if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                    appendError(err, "Invalid " + textKey);
                    return new int[] { 0, 1, -1 };
                }
                String s = String.valueOf(raw).trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) rawText = s;
            }
            String rawVal = null;
            if (mr.has(valueKey) && !mr.isNull(valueKey)) {
                Object raw = mr.opt(valueKey);
                if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                    appendError(err, "Invalid " + valueKey);
                    return new int[] { 0, 1, -1 };
                }
                String s = String.valueOf(raw).trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) rawVal = s;
            }

            if (n != null || d != null) {
                if (n == null || d == null || n < 0 || d <= 0) {
                    appendError(err, "Invalid " + label + " rational");
                    return new int[] { 0, 1, -1 };
                }
                if (rawText != null && !ratiosClose(n, d, rawText)) {
                    appendError(err, "Conflicting " + label + " rational and text");
                    return new int[] { 0, 1, -1 };
                }
                if (rawVal != null && !ratiosClose(n, d, rawVal)) {
                    appendError(err, "Conflicting " + label + " rational and value");
                    return new int[] { 0, 1, -1 };
                }
                return new int[] { n, d, 1 };
            }
            String expr = rawText != null ? rawText : rawVal;
            if (expr != null) {
                int[] pair = parseRatioFromText(expr, true);
                if (pair == null) {
                    appendError(err, "Invalid " + label + " value");
                    return new int[] { 0, 1, -1 };
                }
                if (rawText != null && rawVal != null && !ratiosClose(pair[0], pair[1], rawVal)) {
                    appendError(err, "Conflicting " + label + " values");
                    return new int[] { 0, 1, -1 };
                }
                return new int[] { pair[0], pair[1], 1 };
            }
            return new int[] { 0, 1, 0 };
        } catch (IllegalArgumentException ex) {
            appendError(err, ex.getMessage());
            return new int[] { 0, 1, -1 };
        }
    }

    private static String resolvePenaltyLabel(
            @NonNull JSONObject mr, @NonNull String textKey, @NonNull String valueKey, int num, int den) {
        if (num == 0) {
            return "0";
        }
        String rawText = cleanOptString(mr, textKey, "");
        if (!rawText.isEmpty()) {
            return rawText;
        }
        String rawVal = cleanOptString(mr, valueKey, "");
        if (!rawVal.isEmpty()) {
            return rawVal;
        }
        return formatRatioText(num, den);
    }

    private static void appendError(@NonNull StringBuilder sb, @Nullable String msg) {
        if (msg == null || msg.trim().isEmpty()) return;
        if (sb.length() > 0) sb.append("; ");
        sb.append(msg.trim());
    }

    /**
     * Resolves base and effective duration from W2.1A payloads without double-applying extraMinutesForE.
     * Falls back cleanly to legacy timeLimitMinutes for older Workers and preserves explicit untimed (0).
     */
    public static ResolvedDuration resolveDurationFromPayload(
            @Nullable JSONObject data,
            @Nullable EveExamModels.EffectiveMarkingRules rules,
            int fallbackBaseMinutes) {
        int safeFallbackBase = Math.max(0, fallbackBaseMinutes);
        if (data == null) {
            return new ResolvedDuration(safeFallbackBase, safeFallbackBase, safeFallbackBase * 60, false);
        }
        int extraE = 0;
        if (rules != null && rules.hasOmrFifthOptionEnabled && rules.omrFifthOptionEnabled && rules.hasExtraMinutesForE) {
            extraE = Math.max(0, rules.extraMinutesForE);
        } else if (data.has("extraMinutesForE") && !data.isNull("extraMinutesForE")) {
            int topExtra = Math.max(0, data.optInt("extraMinutesForE", 0));
            boolean omrOn = rules != null && rules.hasOmrFifthOptionEnabled
                    ? rules.omrFifthOptionEnabled
                    : data.optBoolean("omrFifthOptionEnabled", false);
            extraE = omrOn ? topExtra : 0;
        }

        boolean hasBase = data.has("baseTimeLimitMinutes") && !data.isNull("baseTimeLimitMinutes");
        boolean hasEffMin = data.has("effectiveTimeLimitMinutes") && !data.isNull("effectiveTimeLimitMinutes");
        boolean hasEffSec = data.has("effectiveTimeLimitSeconds") && !data.isNull("effectiveTimeLimitSeconds");

        if (hasEffSec) {
            int effSec = Math.max(0, data.optInt("effectiveTimeLimitSeconds", 0));
            int effMin = hasEffMin ? Math.max(0, data.optInt("effectiveTimeLimitMinutes", 0)) : (effSec > 0 ? Math.round(effSec / 60f) : 0);
            int baseMin = hasBase
                    ? Math.max(0, data.optInt("baseTimeLimitMinutes", 0))
                    : (effMin > 0 ? Math.max(0, effMin - extraE) : 0);
            return new ResolvedDuration(baseMin, effMin, effSec, true);
        }
        if (hasEffMin) {
            int effMin = Math.max(0, data.optInt("effectiveTimeLimitMinutes", 0));
            int effSec = effMin * 60;
            int baseMin = hasBase
                    ? Math.max(0, data.optInt("baseTimeLimitMinutes", 0))
                    : (effMin > 0 ? Math.max(0, effMin - extraE) : 0);
            return new ResolvedDuration(baseMin, effMin, effSec, true);
        }
        if (hasBase) {
            int baseMin = Math.max(0, data.optInt("baseTimeLimitMinutes", 0));
            int effMin = baseMin > 0 ? baseMin + extraE : 0;
            return new ResolvedDuration(baseMin, effMin, effMin * 60, true);
        }
        int legacyMin = data.optInt("timeLimitMinutes", 0);
        int chosenMin = legacyMin > 0 ? legacyMin : safeFallbackBase;
        return new ResolvedDuration(chosenMin, chosenMin, chosenMin * 60, false);
    }

    public static EveExamModels.StartAttemptResult parseStartAttemptResult(JSONObject data, String fallbackExamId) {
        if (data == null) {
            return new EveExamModels.StartAttemptResult(false, "", "", 0L, 0, 0, false, Collections.emptyList(), false, 0, 1.0, "0", "0", 10.0);
        }
        boolean alreadySubmitted = data.optBoolean("alreadySubmitted", false);
        String completedAttemptId = data.optString("completedAttemptId", "");
        String clientAttemptId = data.optString("clientAttemptId", "");
        long startedAt = data.optLong("startedAt", 0L);

        EveExamModels.EffectiveMarkingRules parsedRules = parseEffectiveMarkingRules(data.optJSONObject("markingRules"));
        boolean omrEnabled = false;
        boolean hasOmr = parsedRules != null && parsedRules.hasOmrFifthOptionEnabled;
        int extraMinutesForE = parsedRules != null && parsedRules.hasExtraMinutesForE ? parsedRules.extraMinutesForE : 0;
        boolean hasExtra = parsedRules != null && parsedRules.hasExtraMinutesForE;
        boolean topLevelMalformed = false;
        String topLevelErr = "";

        if (hasOmr) {
            omrEnabled = parsedRules.omrFifthOptionEnabled;
        }
        if (data.has("omrFifthOptionEnabled") && !data.isNull("omrFifthOptionEnabled")) {
            try {
                Boolean topOmr = readStrictJsonBoolean(data, "omrFifthOptionEnabled");
                if (topOmr != null) {
                    if (hasOmr && omrEnabled != topOmr) {
                        topLevelMalformed = true;
                        topLevelErr = "Conflicting omrFifthOptionEnabled values";
                    } else if (!hasOmr) {
                        omrEnabled = topOmr;
                        hasOmr = true;
                    }
                }
            } catch (IllegalArgumentException ex) {
                topLevelMalformed = true;
                topLevelErr = ex.getMessage();
            }
        }
        if (data.has("extraMinutesForE") && !data.isNull("extraMinutesForE")) {
            try {
                Integer topExtra = readStrictJsonInt(data, "extraMinutesForE");
                if (topExtra != null) {
                    if (topExtra < 0 || topExtra > 60) {
                        topLevelMalformed = true;
                        topLevelErr = topLevelErr.isEmpty() ? "Invalid extraMinutesForE" : topLevelErr + "; Invalid extraMinutesForE";
                    } else if (!hasExtra) {
                        extraMinutesForE = topExtra;
                        hasExtra = true;
                    }
                }
            } catch (IllegalArgumentException ex) {
                topLevelMalformed = true;
                topLevelErr = topLevelErr.isEmpty() ? ex.getMessage() : topLevelErr + "; " + ex.getMessage();
            }
        }

        if (parsedRules != null && (topLevelMalformed || (hasOmr && !parsedRules.hasOmrFifthOptionEnabled) || (hasExtra && !parsedRules.hasExtraMinutesForE))) {
            String combinedErr = parsedRules.validationError;
            if (!topLevelErr.isEmpty()) {
                combinedErr = combinedErr.isEmpty() ? topLevelErr : combinedErr + "; " + topLevelErr;
            }
            parsedRules = new EveExamModels.EffectiveMarkingRules(
                    parsedRules.hasSnapshot,
                    parsedRules.malformed || topLevelMalformed,
                    combinedErr,
                    parsedRules.questionCount, parsedRules.hasQuestionCount,
                    parsedRules.totalMarks, parsedRules.hasTotalMarks,
                    parsedRules.marksPerQuestionNum, parsedRules.marksPerQuestionDen, parsedRules.hasMarksPerQuestion,
                    parsedRules.wrongPenaltyNum, parsedRules.wrongPenaltyDen, parsedRules.wrongPenaltyText, parsedRules.hasWrongPenalty,
                    parsedRules.explicitEPenaltyNum, parsedRules.explicitEPenaltyDen, parsedRules.explicitEPenaltyText, parsedRules.hasExplicitEPenalty,
                    parsedRules.blankPenaltyNum, parsedRules.blankPenaltyDen, parsedRules.blankPenaltyText, parsedRules.hasBlankPenalty,
                    omrEnabled, hasOmr,
                    omrEnabled ? Math.max(0, extraMinutesForE) : 0, hasExtra,
                    parsedRules.disqualifyBlankPct, parsedRules.hasDisqualifyBlankPct);
        } else if (parsedRules == null && (hasOmr || hasExtra || topLevelMalformed)) {
            parsedRules = new EveExamModels.EffectiveMarkingRules(
                    false, topLevelMalformed, topLevelErr,
                    0, false, 0.0, false,
                    1, 1, false,
                    0, 1, "0", false,
                    0, 1, "0", false,
                    0, 1, "0", false,
                    omrEnabled, hasOmr,
                    omrEnabled ? Math.max(0, extraMinutesForE) : 0, hasExtra,
                    10.0, false);
        }

        ResolvedDuration dur = resolveDurationFromPayload(data, parsedRules, 0);
        // Online /attempts/start timeLimitSeconds is the session's authoritative frozen limit.
        int timeLimit;
        if (data.has("timeLimitSeconds") && !data.isNull("timeLimitSeconds")) {
            timeLimit = Math.max(0, data.optInt("timeLimitSeconds", 0));
        } else {
            timeLimit = dur.effectiveTimeLimitSeconds;
        }
        boolean hasRemaining = data.has("remainingSeconds") && !data.isNull("remainingSeconds");
        int remaining = hasRemaining ? Math.max(0, data.optInt("remainingSeconds", 0)) : timeLimit;
        List<EveExamModels.TestQuestion> questions = parseQuestionsArray(data.optJSONArray("questions"), fallbackExamId, "");

        double mpq = parsedRules != null && parsedRules.hasMarksPerQuestion ? parsedRules.getMarksPerQuestion() : 1.0;
        String wrongText = parsedRules != null && parsedRules.hasWrongPenalty ? parsedRules.wrongPenaltyText : "0";
        String blankText = parsedRules != null && parsedRules.hasBlankPenalty ? parsedRules.blankPenaltyText : "0";
        double disqualifyBlankPct = parsedRules != null && parsedRules.hasDisqualifyBlankPct ? parsedRules.disqualifyBlankPct : 10.0;

        return new EveExamModels.StartAttemptResult(
                alreadySubmitted,
                completedAttemptId,
                clientAttemptId,
                startedAt,
                timeLimit,
                remaining,
                hasRemaining,
                questions,
                omrEnabled,
                omrEnabled ? Math.max(0, extraMinutesForE) : 0,
                mpq,
                wrongText,
                blankText,
                disqualifyBlankPct,
                parsedRules,
                dur.baseTimeLimitMinutes,
                dur.effectiveTimeLimitMinutes,
                dur.hasEffectiveTimeLimit ? dur.effectiveTimeLimitSeconds : timeLimit,
                dur.hasEffectiveTimeLimit
        );
    }

    private static String cleanOptString(JSONObject obj, String key, String fallback) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        String val = obj.optString(key, "").trim();
        if (val.isEmpty() || "null".equalsIgnoreCase(val)) {
            return fallback;
        }
        return val;
    }

    public static List<EveExamModels.TestQuestion> parseQuestionsArray(JSONArray arr, String fallbackExamId, String fallbackTestId) {
        List<EveExamModels.TestQuestion> list = new ArrayList<>();
        if (arr == null) {
            return list;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            String qId = cleanOptString(obj, "id", "");
            if (qId.trim().isEmpty()) {
                if (fallbackTestId != null && !fallbackTestId.trim().isEmpty()) {
                    qId = fallbackTestId.trim() + "_" + i;
                } else {
                    qId = "q_" + (i + 1);
                }
            }
            list.add(new EveExamModels.TestQuestion(
                    qId,
                    cleanOptString(obj, "examId", fallbackExamId != null ? fallbackExamId : ""),
                    i + 1,
                    firstNonEmpty(obj, "questionText", "question_text"),
                    firstNonEmpty(obj, "questionTextHi", "question_text_hi"),
                    firstNonEmpty(obj, "optionA", "option_a"),
                    firstNonEmpty(obj, "optionB", "option_b"),
                    firstNonEmpty(obj, "optionC", "option_c"),
                    firstNonEmpty(obj, "optionD", "option_d"),
                    firstNonEmpty(obj, "optionAHi", "option_a_hi"),
                    firstNonEmpty(obj, "optionBHi", "option_b_hi"),
                    firstNonEmpty(obj, "optionCHi", "option_c_hi"),
                    firstNonEmpty(obj, "optionDHi", "option_d_hi"),
                    cleanOptString(obj, "topic", ""),
                    firstNonEmpty(obj, "imageUrl", "image_url")
            ));
        }
        return list;
    }

    public static EveExamModels.AttemptResult parseAttemptResult(
            JSONObject data,
            String fallbackExamId,
            String fallbackExamName,
            String fallbackCategory,
            String fallbackDisplayName) {
        if (data == null) {
            return null;
        }
        String attemptId = firstNonEmpty(data, "attemptId", "id");
        List<EveExamModels.AttemptAnswerReview> answers = parseAnswerReviewList(data.optJSONArray("answers"));
        int total = data.optInt("total", answers.size());
        int correct = data.optInt("correct", 0);
        EveExamModels.EffectiveMarkingRules parsedRules = parseEffectiveMarkingRules(data.optJSONObject("markingRulesSnapshot"));
        double mpq = parsedRules != null && parsedRules.hasMarksPerQuestion ? parsedRules.getMarksPerQuestion() : 1.0;
        double defaultMax = parsedRules != null && parsedRules.hasTotalMarks ? parsedRules.totalMarks : total * mpq;
        double maxScore = data.optDouble("maxScore", defaultMax);
        if (Double.isNaN(maxScore) || Double.isInfinite(maxScore) || maxScore <= 0.0) {
            maxScore = Math.max(1, total) * mpq;
        }
        boolean hasPositiveTotal = data.has("positiveTotal") && !data.isNull("positiveTotal");
        double positiveTotal = hasPositiveTotal ? data.optDouble("positiveTotal", 0.0) : (correct * mpq);
        if (Double.isNaN(positiveTotal) || Double.isInfinite(positiveTotal)) {
            positiveTotal = correct * mpq;
            hasPositiveTotal = false;
        }
        boolean hasWrongPenaltyTotal = data.has("wrongPenaltyTotal") && !data.isNull("wrongPenaltyTotal");
        double wrongPenaltyTotal = hasWrongPenaltyTotal ? data.optDouble("wrongPenaltyTotal", 0.0) : 0.0;
        if (Double.isNaN(wrongPenaltyTotal) || Double.isInfinite(wrongPenaltyTotal)) {
            wrongPenaltyTotal = 0.0;
            hasWrongPenaltyTotal = false;
        }
        boolean hasBlankPenaltyTotal = data.has("blankPenaltyTotal") && !data.isNull("blankPenaltyTotal");
        double blankPenaltyTotal = hasBlankPenaltyTotal ? data.optDouble("blankPenaltyTotal", 0.0) : 0.0;
        if (Double.isNaN(blankPenaltyTotal) || Double.isInfinite(blankPenaltyTotal)) {
            blankPenaltyTotal = 0.0;
            hasBlankPenaltyTotal = false;
        }
        boolean hasExplicitEPenaltyTotal = data.has("explicitEPenaltyTotal") && !data.isNull("explicitEPenaltyTotal");
        double explicitEPenaltyTotal = hasExplicitEPenaltyTotal ? data.optDouble("explicitEPenaltyTotal", 0.0) : 0.0;
        if (Double.isNaN(explicitEPenaltyTotal) || Double.isInfinite(explicitEPenaltyTotal)) {
            explicitEPenaltyTotal = 0.0;
            hasExplicitEPenaltyTotal = false;
        }
        int unattempted = data.optInt("unattempted", 0);
        boolean hasUnmarkedCount = data.has("unmarkedCount") && !data.isNull("unmarkedCount");
        int unmarkedCount = hasUnmarkedCount ? data.optInt("unmarkedCount", unattempted) : unattempted;
        boolean hasExplicitECount = data.has("explicitECount") && !data.isNull("explicitECount");
        int explicitECount = hasExplicitECount ? data.optInt("explicitECount", 0) : 0;
        boolean disqualifiedBlankRule = data.optBoolean("disqualifiedBlankRule", false);
        boolean omrEnabled = parsedRules != null && parsedRules.hasOmrFifthOptionEnabled && parsedRules.omrFifthOptionEnabled;
        double dqPct = parsedRules != null && parsedRules.hasDisqualifyBlankPct ? parsedRules.disqualifyBlankPct : 10.0;
        String wrongText = parsedRules != null && parsedRules.hasWrongPenalty ? parsedRules.wrongPenaltyText : "0";
        String blankText = parsedRules != null && parsedRules.hasBlankPenalty ? parsedRules.blankPenaltyText : "0";
        boolean lbEnabled = !data.has("leaderboardEnabled") || data.optBoolean("leaderboardEnabled", true);
        int peerCount = data.optInt("peerCount", 0);
        boolean percentileReady = data.optBoolean("percentileReady", false);
        Double percentile = null;
        if (percentileReady && data.has("percentile") && !data.isNull("percentile")) {
            double pct = data.optDouble("percentile", Double.NaN);
            if (!Double.isNaN(pct) && !Double.isInfinite(pct)) {
                percentile = pct;
            }
        }
        return new EveExamModels.AttemptResult(
                attemptId,
                firstNonEmpty(data, "examId", "").isEmpty() ? (fallbackExamId != null ? fallbackExamId : "") : data.optString("examId", ""),
                firstNonEmpty(data, "examName", "").isEmpty() ? (fallbackExamName != null ? fallbackExamName : "Mock Test") : data.optString("examName", "Mock Test"),
                firstNonEmpty(data, "category", "").isEmpty() ? (fallbackCategory != null ? fallbackCategory : "General") : data.optString("category", "General"),
                firstNonEmpty(data, "displayName", "").isEmpty() ? (fallbackDisplayName != null ? fallbackDisplayName : "Student") : data.optString("displayName", "Student"),
                data.optDouble("score", 0.0),
                total,
                correct,
                data.optInt("wrong", 0),
                unattempted,
                data.optLong("timestamp", System.currentTimeMillis()),
                data.optInt("timeTakenSeconds", 0),
                data.optInt("counted", 1),
                answers,
                maxScore,
                positiveTotal,
                wrongPenaltyTotal,
                blankPenaltyTotal,
                unmarkedCount,
                explicitECount,
                disqualifiedBlankRule,
                omrEnabled,
                dqPct,
                mpq,
                wrongText,
                blankText,
                lbEnabled,
                percentile,
                peerCount,
                percentileReady && percentile != null,
                explicitEPenaltyTotal,
                hasPositiveTotal,
                hasWrongPenaltyTotal,
                hasBlankPenaltyTotal,
                hasExplicitEPenaltyTotal,
                hasExplicitECount,
                hasUnmarkedCount,
                parsedRules
        );
    }

    public static List<EveExamModels.AttemptResult> parseAttemptHistory(JSONArray arr) {
        List<EveExamModels.AttemptResult> list = new ArrayList<>();
        if (arr == null) {
            return list;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            EveExamModels.AttemptResult item = parseAttemptResult(obj, "", "Mock Test", "General", "Student");
            if (item != null) {
                list.add(item);
            }
        }
        return list;
    }

    public static List<EveExamModels.AttemptAnswerReview> parseAnswerReviewList(JSONArray arr) {
        List<EveExamModels.AttemptAnswerReview> list = new ArrayList<>();
        if (arr == null) {
            return list;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            list.add(new EveExamModels.AttemptAnswerReview(
                    obj.optString("questionId", ""),
                    obj.optInt("number", i + 1),
                    obj.optString("questionText", ""),
                    obj.optString("questionTextHi", ""),
                    obj.optString("selected", ""),
                    obj.optString("selectedText", ""),
                    obj.optString("selectedTextHi", ""),
                    obj.optString("correct", ""),
                    obj.optString("correctText", ""),
                    obj.optString("correctTextHi", ""),
                    obj.optString("explanation", ""),
                    obj.optString("explanationHi", ""),
                    obj.optString("topic", ""),
                    obj.optBoolean("isBookmarked", false),
                    obj.optInt("timeTakenSeconds", 0),
                    firstNonEmpty(obj, "imageUrl", "image_url"),
                    firstNonEmpty(obj, "explanationImageUrl", "explanation_image_url")
            ));
        }
        return list;
    }

    public static List<EveExamModels.LeaderboardEntry> parseLeaderboardEntries(JSONArray arr) {
        List<EveExamModels.LeaderboardEntry> list = new ArrayList<>();
        if (arr == null) {
            return list;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            Integer delta = (obj.has("rankDelta") && !obj.isNull("rankDelta")) ? obj.optInt("rankDelta") : null;
            String uid = obj.optString("userId", "");
            String pubId = obj.optString("publicId", uid);
            list.add(new EveExamModels.LeaderboardEntry(
                    uid,
                    pubId,
                    obj.optString("examId", ""),
                    obj.optString("examName", ""),
                    obj.optString("displayName", "Student"),
                    obj.optDouble("score", 0.0),
                    obj.optInt("total", 0),
                    obj.optInt("accuracy", 0),
                    obj.optLong("timestamp", 0L),
                    obj.optInt("timeTakenSeconds", 0),
                    delta,
                    obj.optString("photoUrl", "")
            ));
        }
        return list;
    }

    public static EveExamModels.LeaderboardStats parseLeaderboardStats(JSONObject obj) {
        if (obj == null) {
            return null;
        }
        Integer myRank = obj.isNull("myRank") ? null : obj.optInt("myRank", 0);
        Double myScore = obj.isNull("myScore") ? null : obj.optDouble("myScore", 0.0);
        Integer myTime = obj.isNull("myTimeSeconds") ? null : obj.optInt("myTimeSeconds", 0);
        Double myPercentile = obj.isNull("myPercentile") ? null : obj.optDouble("myPercentile", 0.0);
        Integer myRankDelta = (obj.has("myRankDelta") && !obj.isNull("myRankDelta")) ? obj.optInt("myRankDelta") : null;
        Double nextRankScoreGap = (obj.has("nextRankScoreGap") && !obj.isNull("nextRankScoreGap")) ? obj.optDouble("nextRankScoreGap") : null;
        Integer nextRankTargetRank = (obj.has("nextRankTargetRank") && !obj.isNull("nextRankTargetRank")) ? obj.optInt("nextRankTargetRank") : null;
        Double nextRankScore = (obj.has("nextRankScore") && !obj.isNull("nextRankScore")) ? obj.optDouble("nextRankScore") : null;
        String selfPublicId = obj.isNull("selfPublicId") ? "" : obj.optString("selfPublicId", "");
        JSONObject cutoffsObj = obj.optJSONObject("dynamicCutoffs");
        if (cutoffsObj == null || cutoffsObj.length() == 0) {
            cutoffsObj = obj.optJSONObject("cutoffs");
        }
        Map<String, Double> dynamicCutoffs = parseCutoffsMap(cutoffsObj);
        String cutoffSource = firstNonEmpty(obj, "cutoffSource", "mode");
        if (cutoffSource.isEmpty()) cutoffSource = "auto";
        String cutoffMode = firstNonEmpty(obj, "cutoffMode", "mode");
        if (cutoffMode.isEmpty()) cutoffMode = cutoffSource;
        boolean calibrating = obj.optBoolean("calibrating", false);
        boolean estimated = obj.optBoolean("estimated",
                "auto".equalsIgnoreCase(cutoffMode) || "smart_auto".equalsIgnoreCase(cutoffSource));
        int officialCutoffYear = obj.optInt("officialCutoffYear", 0);
        Map<String, Double> officialCutoffs = parseCutoffsMap(obj.optJSONObject("officialCutoffs"));
        JSONObject smartObj = obj.optJSONObject("smartAutoCutoffs");
        int minSample = smartObj != null ? smartObj.optInt("minSample", 30) : 30;
        Map<String, Integer> sampleCountMap = parseIntMap(smartObj != null ? smartObj.optJSONObject("sampleCount") : null);
        Map<String, String> statusByCat = parseStringMap(smartObj != null ? smartObj.optJSONObject("statusByCategory") : null);
        return new EveExamModels.LeaderboardStats(
                obj.optInt("participants", 0),
                obj.optDouble("topperScore", 0.0),
                obj.optDouble("averageScore", 0.0),
                myRank,
                myScore,
                myTime,
                myPercentile,
                dynamicCutoffs,
                cutoffSource,
                calibrating,
                myRankDelta,
                nextRankScoreGap,
                nextRankTargetRank,
                nextRankScore,
                selfPublicId,
                cutoffMode,
                estimated,
                officialCutoffYear,
                officialCutoffs,
                minSample,
                sampleCountMap,
                statusByCat
        );
    }

    private static String firstNonEmpty(JSONObject obj, String key1, String key2) {
        if (obj == null) {
            return "";
        }
        String v1 = obj.isNull(key1) ? "" : obj.optString(key1, "");
        if (v1 != null && !v1.trim().isEmpty() && !"null".equalsIgnoreCase(v1.trim())) {
            return v1;
        }
        if (key2 == null || key2.isEmpty()) {
            return "";
        }
        String v2 = obj.isNull(key2) ? "" : obj.optString(key2, "");
        return (v2 != null && !"null".equalsIgnoreCase(v2.trim())) ? v2 : "";
    }

    public void togglePinExam(String examId, ApiCallback<Boolean> callback) {
        String normalizedId = examId != null ? examId.trim() : "";
        if (normalizedId.isEmpty()) {
            postComplete(callback, false, "Invalid exam.");
            return;
        }
        final Set<String> previousPins = new HashSet<>(pinnedExamIds);
        final boolean wasPinned = previousPins.contains(normalizedId);
        final boolean optimisticPinned = !wasPinned;

        Set<String> nextPins = new HashSet<>(previousPins);
        if (optimisticPinned) {
            nextPins.add(normalizedId);
        } else {
            nextPins.remove(normalizedId);
        }
        applyPinnedIdsAndNotify(nextPins);

        withFreshToken(new ApiCallback<Boolean>() {
            @Override
            public void onComplete(Boolean data, String errorMessage) {
                if (errorMessage != null && !errorMessage.isEmpty()) {
                    applyPinnedIdsAndNotify(previousPins);
                    postComplete(callback, wasPinned, errorMessage);
                    return;
                }
                postComplete(callback, data != null ? data : optimisticPinned, "");
            }
        }, token -> {
            boolean serverPinned = backendClient.toggleExamPin(token, normalizedId);
            Set<String> syncedPins = new HashSet<>(pinnedExamIds);
            if (serverPinned) {
                syncedPins.add(normalizedId);
            } else {
                syncedPins.remove(normalizedId);
            }
            applyPinnedIdsAndNotify(syncedPins);
            postComplete(callback, serverPinned, "");
        });
    }

    private void applyPinnedIdsAndNotify(Set<String> pins) {
        Set<String> copy = pins != null ? Collections.unmodifiableSet(new HashSet<>(pins)) : Collections.emptySet();
        pinnedExamIds = copy;
        storage().savePinnedExamIds(copy);
        storage().clearSyncVersion();
        EveExamModels.ExamCatalogResult prev = currentResult;
        if (prev != null && !prev.exams.isEmpty()) {
            List<EveExamModels.ExamSummary> baseSorted = new ArrayList<>(prev.exams.size());
            for (EveExamModels.ExamSummary ex : prev.exams) {
                baseSorted.add(ex.withPinned(copy.contains(ex.id)));
            }
            Collections.sort(baseSorted, Comparator.comparing(e -> e.examName.toLowerCase()));
            List<EveExamModels.ExamSummary> reordered = EveExamDialogsMapper.sortExamsByPin(baseSorted);
            publishResult(new EveExamModels.ExamCatalogResult(prev.state, reordered, prev.errorMessage));
        }
    }

    private static Set<String> parsePinnedIds(JSONArray arr) {
        Set<String> out = new HashSet<>();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            String id = arr.optString(i, "").trim();
            if (!id.isEmpty()) {
                out.add(id);
            }
        }
        return out;
    }

    public static List<EveExamModels.ExamSummary> parseExamCatalog(JSONArray examsJson, JSONArray testsJson) {
        return parseExamCatalog(examsJson, testsJson, Collections.emptySet());
    }

    public static List<EveExamModels.ExamSummary> parseAllExamsCatalog(
            JSONArray examsJson,
            JSONArray testsJson,
            Set<String> pinnedIds) {
        return parseExamCatalogInternal(examsJson, testsJson, pinnedIds, false);
    }

    public static List<EveExamModels.ExamSummary> parseExamCatalog(
            JSONArray examsJson,
            JSONArray testsJson,
            Set<String> pinnedIds) {
        return parseExamCatalogInternal(examsJson, testsJson, pinnedIds, true);
    }

    private static List<EveExamModels.ExamSummary> parseExamCatalogInternal(
            JSONArray examsJson,
            JSONArray testsJson,
            Set<String> pinnedIds,
            boolean mainExamsOnly) {
        Map<String, Integer> liveCountByExam = new HashMap<>();
        Map<String, EveExamModels.GeneratedTestSummary> latestLiveByExam = new HashMap<>();

        if (testsJson != null) {
            List<EveExamModels.GeneratedTestSummary> tests = parseGeneratedTests(testsJson);
            for (EveExamModels.GeneratedTestSummary test : tests) {
                if (!test.isLive() || test.examId.isEmpty()) {
                    continue;
                }
                Integer prevCount = liveCountByExam.get(test.examId);
                liveCountByExam.put(test.examId, (prevCount == null ? 0 : prevCount) + 1);
                EveExamModels.GeneratedTestSummary existing = latestLiveByExam.get(test.examId);
                if (existing == null || test.generatedAtMs > existing.generatedAtMs) {
                    latestLiveByExam.put(test.examId, test);
                }
            }
        }

        List<EveExamModels.ExamSummary> list = new ArrayList<>();
        if (examsJson == null) {
            return list;
        }
        Map<String, String> publishModeById = new HashMap<>();
        for (int i = 0; i < examsJson.length(); i++) {
            JSONObject obj = examsJson.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            String id = obj.optString("id", "").trim();
            if (!id.isEmpty()) {
                publishModeById.put(id, obj.optString("publishMode", "inherit"));
            }
        }
        for (int i = 0; i < examsJson.length(); i++) {
            JSONObject obj = examsJson.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            String id = obj.optString("id", "");
            if (id.trim().isEmpty()) {
                continue;
            }
            String publishMode = obj.optString("publishMode", "inherit");
            if (EveExamModels.ExamSummary.isHiddenPublishMode(publishMode)) {
                continue;
            }
            String parentExamId = obj.optString("parentExamId", "");
            String cleanParentId = parentExamId.trim();
            if (!cleanParentId.isEmpty()) {
                String parentPublishMode = publishModeById.get(cleanParentId);
                if (parentPublishMode == null || EveExamModels.ExamSummary.isHiddenPublishMode(parentPublishMode)) {
                    continue;
                }
            }
            boolean hasServerLiveCount = obj.has("liveTestCount") && !obj.isNull("liveTestCount");
            int parsedLiveCount = liveCountByExam.containsKey(id) ? liveCountByExam.get(id) : 0;
            int liveCount = hasServerLiveCount ? Math.max(0, obj.optInt("liveTestCount", 0)) : parsedLiveCount;
            int totalTestCount = obj.has("totalTestCount") && !obj.isNull("totalTestCount")
                    ? Math.max(liveCount, obj.optInt("totalTestCount", liveCount))
                    : liveCount;
            int subExamCount = Math.max(0, obj.optInt("subExamCount", 0));
            EveExamModels.GeneratedTestSummary latestTest = latestLiveByExam.get(id);
            String nextLabel = latestTest != null ? latestTest.getDisplayTitle() : "";
            long lastGenTimeMs = obj.optLong("lastGenerationTime", 0L);
            long bestTimeMs = latestTest != null && latestTest.generatedAtMs > 0 ? latestTest.generatedAtMs : lastGenTimeMs;
            int dateSec = bestTimeMs > 0 ? (int) (bestTimeMs / 1000L) : 0;

            JSONObject mr = obj.optJSONObject("markingRules");
            int qCount = obj.optInt("questionCount", 20);
            int mpqNum = mr != null ? mr.optInt("marksPerQuestionNum", 1) : 1;
            int mpqDen = mr != null ? mr.optInt("marksPerQuestionDen", 1) : 1;
            double mpq = mpqDen > 0 ? ((double) mpqNum / (double) mpqDen) : 1.0;
            if (mpq <= 0.0) mpq = 1.0;
            double totalMarks = mr != null ? mr.optDouble("totalMarks", qCount * mpq) : (qCount * mpq);
            boolean omrFifth = obj.optBoolean("omrFifthOptionEnabled",
                    mr != null && mr.optBoolean("omrFifthOptionEnabled", false));
            String blankPenaltyText = mr != null ? firstNonEmpty(mr, "blankPenaltyText", "") : "0";
            double dqPct = mr != null ? mr.optDouble("disqualifyBlankPct", 10.0) : 10.0;
            int extraMinE = mr != null ? mr.optInt("extraMinutesForE", 0) : 0;

            EveExamModels.ExamSummary summary = new EveExamModels.ExamSummary(
                    id,
                    obj.optString("examName", ""),
                    obj.optInt("timeLimitMinutes", 30),
                    obj.optString("category", "General"),
                    qCount,
                    obj.optString("testNumber", "Test 1"),
                    obj.optString("negativeMarkingText", "0"),
                    parentExamId,
                    publishMode,
                    lastGenTimeMs,
                    liveCount,
                    nextLabel,
                    dateSec,
                    pinnedIds != null && pinnedIds.contains(id),
                    firstNonEmpty(obj, "avatarUrl", firstNonEmpty(obj, "imageUrl", firstNonEmpty(obj, "avatar_url", "image_url"))),
                    firstNonEmpty(obj, "avatarEmoji", firstNonEmpty(obj, "avatar_emoji", "")),
                    !obj.isNull("avatarColor")
                            ? obj.optInt("avatarColor", -1)
                            : (obj.isNull("avatar_color") ? -1 : obj.optInt("avatar_color", -1)),
                    firstNonEmpty(obj, "syllabusUrl", "syllabus_url"),
                    firstNonEmpty(obj, "syllabusFileName", "syllabus_file_name"),
                    parseCutoffsMap(obj.optJSONObject("cutoffs")),
                    Math.max(1, Math.min(10, obj.optInt("autoGenCount", obj.optInt("auto_gen_count", 1)))),
                    firstNonEmpty(obj, "aiLanguage", "ai_language"),
                    totalTestCount,
                    subExamCount,
                    firstNonEmpty(obj, "accessRule", "access_rule"),
                    obj.optInt("freeMockLimit", obj.optInt("free_mock_limit", 0)),
                    firstNonEmpty(obj, "targetExamDate", "target_exam_date"),
                    !obj.has("enableFullTests") || obj.optBoolean("enableFullTests", true),
                    !obj.has("enableTopicTests") || obj.optBoolean("enableTopicTests", true),
                    !obj.has("enablePyqTests") || obj.optBoolean("enablePyqTests", true),
                    !obj.has("enableLeaderboard") || obj.optBoolean("enableLeaderboard", true),
                    firstNonEmpty(obj, "cutoffMode", "cutoff_mode"),
                    obj.optInt("officialCutoffYear", obj.optInt("official_cutoff_year", 0)),
                    parseCutoffsMap(obj.optJSONObject("officialCutoffs")),
                    obj.optInt("autoCutoffMinSample", obj.optInt("auto_cutoff_min_sample", 30)),
                    totalMarks,
                    mpq,
                    omrFifth,
                    blankPenaltyText,
                    dqPct,
                    extraMinE
            );
            if (!mainExamsOnly || summary.isMainExam()) {
                list.add(summary);
            }
        }
        Collections.sort(list, Comparator.comparing(e -> e.examName.toLowerCase()));
        return EveExamDialogsMapper.sortExamsByPin(list);
    }

    public static Map<String, Double> parseCutoffsMap(JSONObject cutoffsObj) {
        if (cutoffsObj == null || cutoffsObj.length() == 0) {
            return Collections.emptyMap();
        }
        Map<String, Double> map = new LinkedHashMap<>();
        Iterator<String> it = cutoffsObj.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null || key.trim().isEmpty() || cutoffsObj.isNull(key)) {
                continue;
            }
            double val = cutoffsObj.optDouble(key, Double.NaN);
            if (!Double.isNaN(val) && !Double.isInfinite(val) && val >= 0.0) {
                map.put(key.trim(), val);
            }
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    private static Map<String, Integer> parseIntMap(JSONObject obj) {
        if (obj == null || obj.length() == 0) {
            return Collections.emptyMap();
        }
        Map<String, Integer> map = new LinkedHashMap<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null || key.trim().isEmpty() || obj.isNull(key)) {
                continue;
            }
            int val = obj.optInt(key, -1);
            if (val >= 0) {
                map.put(key.trim(), val);
            }
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    private static Map<String, String> parseStringMap(JSONObject obj) {
        if (obj == null || obj.length() == 0) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new LinkedHashMap<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null || key.trim().isEmpty() || obj.isNull(key)) {
                continue;
            }
            String val = obj.optString(key, "").trim();
            if (!val.isEmpty()) {
                map.put(key.trim(), val);
            }
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    public static List<EveExamModels.GeneratedTestSummary> parseGeneratedTests(JSONArray arr) {
        List<EveExamModels.GeneratedTestSummary> list = new ArrayList<>();
        if (arr == null) {
            return list;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            String id = obj.optString("id", "");
            if (id.trim().isEmpty()) {
                continue;
            }
            int legacyTimeLimit = obj.optInt("timeLimitMinutes", obj.optInt("time_limit_minutes", 0));
            EveExamModels.EffectiveMarkingRules parsedRules = parseEffectiveMarkingRules(obj.optJSONObject("markingRules"));
            String rulesError = firstNonEmpty(obj, "markingRulesError", "");
            boolean hasTopOmr = obj.has("omrFifthOptionEnabled") && !obj.isNull("omrFifthOptionEnabled");
            boolean topOmrEnabled = false;
            if (hasTopOmr) {
                Object rawTopOmr = obj.opt("omrFifthOptionEnabled");
                if (rawTopOmr instanceof Boolean) {
                    topOmrEnabled = (Boolean) rawTopOmr;
                } else {
                    hasTopOmr = false;
                    if (rulesError.isEmpty()) {
                        rulesError = "Invalid omrFifthOptionEnabled";
                    }
                }
            }
            boolean hasOmrOverride = (parsedRules != null && parsedRules.hasOmrFifthOptionEnabled) || hasTopOmr;
            boolean omrEnabled = (parsedRules != null && parsedRules.hasOmrFifthOptionEnabled)
                    ? parsedRules.omrFifthOptionEnabled
                    : topOmrEnabled;
            ResolvedDuration resolvedDuration = resolveDurationFromPayload(obj, parsedRules, legacyTimeLimit);
            int extraMinForE = 0;
            if (hasOmrOverride && omrEnabled) {
                if (parsedRules != null && parsedRules.hasExtraMinutesForE) {
                    extraMinForE = Math.max(0, parsedRules.extraMinutesForE);
                } else if (obj.has("extraMinutesForE") && !obj.isNull("extraMinutesForE")) {
                    extraMinForE = Math.max(0, obj.optInt("extraMinutesForE", 0));
                }
            }
            list.add(new EveExamModels.GeneratedTestSummary(
                    id,
                    obj.optString("examId", ""),
                    obj.optString("examName", ""),
                    obj.optString("testNumber", ""),
                    obj.optString("title", ""),
                    obj.optLong("generatedAt", 0L),
                    obj.optString("status", "paused"),
                    obj.optInt("questionCount", 0),
                    obj.optLong("availableFrom", 0L),
                    firstNonEmpty(obj, "avatarUrl", ""),
                    firstNonEmpty(obj, "avatarEmoji", ""),
                    obj.isNull("avatarColor") ? -1 : obj.optInt("avatarColor", -1),
                    firstNonEmpty(obj, "testKind", "full"),
                    firstNonEmpty(obj, "topicId", ""),
                    firstNonEmpty(obj, "topicTitle", ""),
                    firstNonEmpty(obj, "cycleTag", ""),
                    legacyTimeLimit,
                    firstNonEmpty(obj, "reviewStatus", ""),
                    firstNonEmpty(obj, "difficulty", ""),
                    firstNonEmpty(obj, "difficultyMode", firstNonEmpty(obj, "difficulty_mode", "")),
                    obj.optBoolean("hasCustomAvatar", obj.optBoolean("has_custom_avatar", false)),
                    firstNonEmpty(obj, "avatarSource", firstNonEmpty(obj, "avatar_source", "default")),
                    parsedRules,
                    resolvedDuration.baseTimeLimitMinutes,
                    extraMinForE,
                    resolvedDuration.effectiveTimeLimitMinutes,
                    resolvedDuration.effectiveTimeLimitSeconds,
                    resolvedDuration.hasEffectiveTimeLimit,
                    hasOmrOverride,
                    omrEnabled,
                    rulesError
            ));
        }
        return list;
    }

    private void publishResult(EveExamModels.ExamCatalogResult result) {
        currentResult = result;
        notifyListeners(result);
    }

    private void notifyListeners(EveExamModels.ExamCatalogResult result) {
        mainHandler.post(() -> {
            for (CatalogListener listener : listeners) {
                listener.onExamCatalogUpdated(result);
            }
        });
    }

    public void loadStudyHubSummary(ApiCallback<EveExamModels.StudyHubSummary> callback) {
        withFreshToken(callback, token -> {
            JSONObject root = backendClient.getJsonRoot("/api/attempts/study-summary?tzOffsetMinutes=330", token);
            JSONObject data = root.optJSONObject("data");
            postComplete(callback, parseStudyHubSummary(data), "");
        });
    }

    public void updateDailyStudyGoal(int dailyQuestionGoal, ApiCallback<Integer> callback) {
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("dailyQuestionGoal", dailyQuestionGoal);
            JSONObject root = backendClient.putJsonRoot("/api/attempts/study-goal", token, payload);
            JSONObject data = root.optJSONObject("data");
            int savedGoal = data != null ? data.optInt("dailyQuestionGoal", dailyQuestionGoal) : dailyQuestionGoal;
            postComplete(callback, savedGoal, "");
        });
    }

    public List<EveExamModels.BookmarkedQuestion> getCachedBookmarks() {
        List<EveExamModels.BookmarkedQuestion> current = cachedBookmarks;
        if (current != null && !current.isEmpty()) {
            return current;
        }
        try {
            List<EveExamModels.BookmarkedQuestion> parsed = Collections.unmodifiableList(
                    parseBookmarkedQuestions(storage().loadBookmarksJson()));
            if (!parsed.isEmpty()) {
                cachedBookmarks = parsed;
            }
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "getCachedBookmarks failed", t);
            return Collections.emptyList();
        }
    }

    public void loadBookmarks(ApiCallback<List<EveExamModels.BookmarkedQuestion>> callback) {
        withFreshToken(callback, token -> {
            JSONObject root = backendClient.getJsonRoot("/api/bookmarks", token);
            JSONArray arr = root.optJSONArray("data");
            if (arr != null) {
                storage().saveBookmarks(arr);
            }
            List<EveExamModels.BookmarkedQuestion> parsed = Collections.unmodifiableList(parseBookmarkedQuestions(arr));
            cachedBookmarks = parsed;
            postComplete(callback, parsed, "");
        });
    }

    public void updateBookmarkNote(String questionId, String personalNote, ApiCallback<String> callback) {
        withFreshToken(callback, token -> {
            String safeId = URLEncoder.encode(questionId != null ? questionId : "", StandardCharsets.UTF_8.name());
            JSONObject payload = new JSONObject();
            payload.put("personalNote", personalNote != null ? personalNote : "");
            JSONObject root = backendClient.putJsonRoot("/api/bookmarks/" + safeId + "/note", token, payload);
            JSONObject data = root.optJSONObject("data");
            String savedNote = data != null ? data.optString("personalNote", "") : "";
            long updatedAt = data != null ? data.optLong("noteUpdatedAt", System.currentTimeMillis()) : System.currentTimeMillis();
            storage().updateBookmarkNoteLocal(questionId, savedNote, updatedAt);
            storage().clearSyncVersion();
            cachedBookmarks = Collections.unmodifiableList(parseBookmarkedQuestions(storage().loadBookmarksJson()));
            postComplete(callback, savedNote, "");
        });
    }

    public void removeBookmark(String questionId, ApiCallback<Boolean> callback) {
        withFreshToken(callback, token -> {
            String safeId = URLEncoder.encode(questionId != null ? questionId : "", StandardCharsets.UTF_8.name());
            backendClient.deleteJsonRoot("/api/bookmarks/" + safeId, token);
            storage().deleteBookmarkLocal(questionId);
            storage().clearSyncVersion();
            cachedBookmarks = Collections.unmodifiableList(parseBookmarkedQuestions(storage().loadBookmarksJson()));
            postComplete(callback, true, "");
        });
    }

    public static EveExamModels.StudyHubSummary parseStudyHubSummary(@Nullable JSONObject data) {
        if (data == null) {
            return new EveExamModels.StudyHubSummary(0, 0, "", "", 0, 0, 20, 0L, 0, Collections.emptyList(), Collections.emptyList());
        }
        List<EveExamModels.StudyTopicStat> weakTopics = new ArrayList<>();
        JSONArray weakArr = data.optJSONArray("weakTopics");
        if (weakArr != null) {
            for (int i = 0; i < weakArr.length(); i++) {
                JSONObject o = weakArr.optJSONObject(i);
                if (o == null) continue;
                String topic = cleanOptString(o, "topic", "");
                if (topic.isEmpty()) continue;
                weakTopics.add(new EveExamModels.StudyTopicStat(
                        topic,
                        o.optInt("totalCount", 0),
                        o.optInt("attemptedCount", 0),
                        o.optInt("correctCount", 0),
                        o.optInt("wrongCount", 0),
                        o.optInt("accuracyPercent", 0)
                ));
            }
        }
        List<EveExamModels.StudyWrongQuestion> wrongQueue = new ArrayList<>();
        JSONArray wrongArr = data.optJSONArray("wrongRevisionQueue");
        if (wrongArr != null) {
            for (int i = 0; i < wrongArr.length(); i++) {
                JSONObject o = wrongArr.optJSONObject(i);
                if (o == null) continue;
                wrongQueue.add(new EveExamModels.StudyWrongQuestion(
                        cleanOptString(o, "questionId", ""),
                        cleanOptString(o, "questionText", ""),
                        cleanOptString(o, "questionTextHi", ""),
                        cleanOptString(o, "optionA", ""),
                        cleanOptString(o, "optionB", ""),
                        cleanOptString(o, "optionC", ""),
                        cleanOptString(o, "optionD", ""),
                        cleanOptString(o, "optionAHi", ""),
                        cleanOptString(o, "optionBHi", ""),
                        cleanOptString(o, "optionCHi", ""),
                        cleanOptString(o, "optionDHi", ""),
                        cleanOptString(o, "selected", ""),
                        cleanOptString(o, "selectedText", ""),
                        cleanOptString(o, "selectedTextHi", ""),
                        cleanOptString(o, "correct", ""),
                        cleanOptString(o, "correctText", ""),
                        cleanOptString(o, "correctTextHi", ""),
                        cleanOptString(o, "explanation", ""),
                        cleanOptString(o, "explanationHi", ""),
                        cleanOptString(o, "topic", ""),
                        cleanOptString(o, "examId", ""),
                        cleanOptString(o, "examName", ""),
                        o.optLong("timestamp", 0L),
                        o.optBoolean("isPyq", false),
                        o.optInt("pyqYear", 0),
                        cleanOptString(o, "pyqPaper", "")
                ));
            }
        }
        return new EveExamModels.StudyHubSummary(
                data.optInt("dailyStreak", 0),
                data.optInt("longestStreak", 0),
                cleanOptString(data, "lastActiveDate", ""),
                cleanOptString(data, "todayDate", ""),
                data.optInt("todayAttemptCount", 0),
                data.optInt("todayQuestionsAnswered", 0),
                data.optInt("dailyQuestionGoal", 20),
                data.optLong("goalUpdatedAt", 0L),
                data.optInt("bookmarksCount", 0),
                weakTopics,
                wrongQueue
        );
    }

    public static List<EveExamModels.BookmarkedQuestion> parseBookmarkedQuestions(@Nullable JSONArray arr) {
        List<EveExamModels.BookmarkedQuestion> list = new ArrayList<>();
        if (arr == null) {
            return list;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            list.add(new EveExamModels.BookmarkedQuestion(
                    cleanOptString(o, "questionId", ""),
                    cleanOptString(o, "examId", ""),
                    cleanOptString(o, "examName", ""),
                    o.optInt("questionNumber", i + 1),
                    cleanOptString(o, "questionText", ""),
                    cleanOptString(o, "questionTextHi", ""),
                    cleanOptString(o, "optionA", ""),
                    cleanOptString(o, "optionB", ""),
                    cleanOptString(o, "optionC", ""),
                    cleanOptString(o, "optionD", ""),
                    cleanOptString(o, "optionAHi", ""),
                    cleanOptString(o, "optionBHi", ""),
                    cleanOptString(o, "optionCHi", ""),
                    cleanOptString(o, "optionDHi", ""),
                    cleanOptString(o, "correctAnswer", ""),
                    cleanOptString(o, "explanation", ""),
                    cleanOptString(o, "explanationHi", ""),
                    cleanOptString(o, "topic", ""),
                    o.optBoolean("isPyq", false),
                    o.optInt("pyqYear", 0),
                    cleanOptString(o, "pyqPaper", ""),
                    o.optLong("bookmarkedAt", 0L),
                    cleanOptString(o, "personalNote", ""),
                    o.optLong("noteUpdatedAt", 0L)
            ));
        }
        return list;
    }

    // ---- Pack 9B: Mistake Notebook, Mastery & Durable Pending-Submit Flush ----

    public void loadMistakeNotebook(
            @Nullable String examId,
            @Nullable String topic,
            boolean includeMastered,
            @NonNull ApiCallback<EveExamModels.MistakeNotebookData> callback) {
        withFreshToken(callback, token -> {
            StringBuilder url = new StringBuilder("/api/attempts/mistakes?limit=200&filter=all");
            if (includeMastered) {
                url.append("&includeMastered=1");
            }
            if (examId != null && !examId.trim().isEmpty()) {
                url.append("&examId=").append(android.net.Uri.encode(examId.trim()));
            }
            if (topic != null && !topic.trim().isEmpty()) {
                url.append("&topic=").append(android.net.Uri.encode(topic.trim()));
            }
            JSONObject root = backendClient.getJsonRoot(url.toString(), token);
            JSONArray dataArr = root != null ? root.optJSONArray("data") : null;
            List<EveExamModels.MistakeItem> items = parseMistakeItems(dataArr);
            List<EveExamModels.MistakeFacetExam> exams = new ArrayList<>();
            JSONArray examsArr = root != null ? root.optJSONArray("exams") : null;
            if (examsArr != null) {
                for (int i = 0; i < examsArr.length(); i++) {
                    JSONObject eo = examsArr.optJSONObject(i);
                    if (eo == null) continue;
                    exams.add(new EveExamModels.MistakeFacetExam(
                            cleanOptString(eo, "examId", ""),
                            cleanOptString(eo, "examName", "Exam"),
                            eo.optInt("count", 0)));
                }
            }
            List<EveExamModels.MistakeFacetTopic> topics = new ArrayList<>();
            JSONArray topicsArr = root != null ? root.optJSONArray("topics") : null;
            if (topicsArr != null) {
                for (int i = 0; i < topicsArr.length(); i++) {
                    JSONObject to = topicsArr.optJSONObject(i);
                    if (to == null) continue;
                    String tl = cleanOptString(to, "topic", "");
                    if (!tl.isEmpty()) {
                        topics.add(new EveExamModels.MistakeFacetTopic(tl, to.optInt("count", 0)));
                    }
                }
            }
            int totalMistakes = root != null ? root.optInt("totalMistakes", items.size()) : items.size();
            int masteredCount = root != null ? root.optInt("masteredCount", 0) : 0;
            EveExamModels.MistakeNotebookData result = new EveExamModels.MistakeNotebookData(
                    items, totalMistakes, masteredCount, exams, topics);
            postComplete(callback, result, "");
        });
    }

    public static List<EveExamModels.MistakeItem> parseMistakeItems(@Nullable JSONArray arr) {
        List<EveExamModels.MistakeItem> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            list.add(new EveExamModels.MistakeItem(
                    cleanOptString(o, "questionId", ""),
                    cleanOptString(o, "examId", ""),
                    cleanOptString(o, "examName", ""),
                    cleanOptString(o, "topic", ""),
                    cleanOptString(o, "questionText", ""),
                    cleanOptString(o, "questionTextHi", ""),
                    cleanOptString(o, "selected", ""),
                    cleanOptString(o, "selectedText", ""),
                    cleanOptString(o, "selectedTextHi", ""),
                    cleanOptString(o, "correct", ""),
                    cleanOptString(o, "correctText", ""),
                    cleanOptString(o, "correctTextHi", ""),
                    cleanOptString(o, "explanation", ""),
                    cleanOptString(o, "explanationHi", ""),
                    o.optBoolean("explanationsLocked", false),
                    cleanOptString(o, "optionA", ""),
                    cleanOptString(o, "optionB", ""),
                    cleanOptString(o, "optionC", ""),
                    cleanOptString(o, "optionD", ""),
                    cleanOptString(o, "optionAHi", ""),
                    cleanOptString(o, "optionBHi", ""),
                    cleanOptString(o, "optionCHi", ""),
                    cleanOptString(o, "optionDHi", ""),
                    o.optInt("timesMissed", 1),
                    o.optBoolean("mastered", false),
                    o.optLong("timestamp", 0L)));
        }
        return list;
    }

    public void setMistakesMastered(
            @NonNull List<String> questionIds,
            boolean mastered,
            @NonNull String source,
            @Nullable ApiCallback<Boolean> callback) {
        if (questionIds.isEmpty()) {
            if (callback != null) {
                postComplete(callback, Boolean.TRUE, "");
            }
            return;
        }
        ApiCallback<Boolean> safeCb = callback != null ? callback : (ok, err) -> {};
        withFreshToken(safeCb, token -> {
            JSONArray idsArr = new JSONArray();
            for (String qId : questionIds) {
                if (qId != null && !qId.trim().isEmpty()) {
                    idsArr.put(qId.trim());
                }
            }
            if (idsArr.length() == 0) {
                postComplete(safeCb, Boolean.TRUE, "");
                return;
            }
            JSONObject payload = new JSONObject();
            payload.put("questionIds", idsArr);
            payload.put("mastered", mastered);
            payload.put("source", "manual".equals(source) ? "manual" : "drill");
            backendClient.postJsonRoot("/api/attempts/mistakes/master", token, payload);
            postComplete(safeCb, Boolean.TRUE, "");
        });
    }

    public boolean hasPendingSubmit(@Nullable String attemptKey) {
        return getPendingSubmitRecord(attemptKey) != null;
    }

    @Nullable
    public EveExamModels.PendingSubmitRecord getPendingSubmitRecord(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return null;
        String ownerUid = getCurrentOwnerUid();
        if (ownerUid.isEmpty()) return null;
        EveExamModels.PendingSubmitRecord rec = storage().loadPendingSubmitRecord(ownerUid, attemptKey.trim());
        if (rec == null || rec.state == EveExamModels.PendingSubmitState.COMPLETED) {
            return null;
        }
        return rec;
    }

    @Nullable
    public EveExamModels.AttemptResult getRecentSubmittedAttempt(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return null;
        return recentSubmittedAttempts.get(attemptKey.trim());
    }

    @Nullable
    public EveExamModels.PendingSubmitRecord getPendingSubmitRecord(
            @Nullable String ownerUid,
            @Nullable String attemptKey,
            @Nullable String clientAttemptId) {
        if (ownerUid == null || ownerUid.trim().isEmpty()
                || attemptKey == null || attemptKey.trim().isEmpty()
                || clientAttemptId == null || clientAttemptId.trim().isEmpty()) {
            return null;
        }
        EveExamModels.PendingSubmitRecord rec = storage().loadPendingSubmitRecord(
                ownerUid.trim(), attemptKey.trim(), clientAttemptId.trim());
        if (rec == null || rec.state == EveExamModels.PendingSubmitState.COMPLETED) {
            return null;
        }
        return rec;
    }

    /**
     * Recovers ONE exact owner/attempt/clientAttemptId pending submission without running
     * a global flush or inferring completion from a missing row or read error.
     */
    public void recoverSinglePendingSubmit(
            int expectedAccountSlot,
            @Nullable String expectedOwnerUid,
            long expectedAccountGeneration,
            @Nullable EveStorage explicitStorage,
            @Nullable String attemptKey,
            @Nullable String clientAttemptId,
            boolean manualRetry,
            @NonNull java.util.function.Consumer<RecoveryOutcome> callback) {
        final String cleanOwner = expectedOwnerUid != null ? expectedOwnerUid.trim() : "";
        final String cleanKey = attemptKey != null ? attemptKey.trim() : "";
        final String cleanCid = clientAttemptId != null ? clientAttemptId.trim() : "";
        if (cleanOwner.isEmpty() || cleanKey.isEmpty() || cleanCid.isEmpty()) {
            mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                    RecoveryStatus.NOT_FOUND, null, null, "No matching saved submission identity found.", 0)));
            return;
        }
        if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
            mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                    RecoveryStatus.ACCOUNT_CHANGED, null, null,
                    "Account changed. Sign in as the original student to recover this submission.", 401)));
            return;
        }
        final EveStorage capturedStorage = explicitStorage != null ? explicitStorage : storageForAccount(expectedAccountSlot);
        ioExecutor.execute(() -> {
            if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                        RecoveryStatus.ACCOUNT_CHANGED, null, null,
                        "Account changed before reading saved submission.", 401)));
                return;
            }
            final EveExamModels.PendingSubmitRecord rec;
            try {
                rec = capturedStorage.loadPendingSubmitRecord(cleanOwner, cleanKey, cleanCid);
            } catch (Throwable t) {
                mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                        RecoveryStatus.STORAGE_ERROR, null, null,
                        "Could not read saved submission from device storage.", 0)));
                return;
            }
            if (rec == null || !cleanOwner.equals(rec.ownerUid) || !cleanCid.equals(rec.clientAttemptId)) {
                mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                        RecoveryStatus.NOT_FOUND, null, null,
                        "Saved submission record could not be found on this device. It has not been marked complete.", 0)));
                return;
            }
            if (rec.state == EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED && !manualRetry) {
                mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                        RecoveryStatus.REJECTED, null, rec,
                        !rec.lastError.isEmpty() ? rec.lastError : "Submission was rejected by server.", rec.lastHttpStatus)));
                return;
            }
            if (rec.state == EveExamModels.PendingSubmitState.AUTH_REQUIRED && !manualRetry) {
                mainHandler.post(() -> callback.accept(new RecoveryOutcome(
                        RecoveryStatus.AUTH_REQUIRED, null, rec,
                        !rec.lastError.isEmpty() ? rec.lastError : "Sign in again as the original student to recover.", 401)));
                return;
            }
            executePendingRecordSubmit(
                    expectedAccountSlot,
                    expectedAccountGeneration,
                    capturedStorage,
                    rec,
                    true,
                    outcome -> {
                        if (outcome == null) {
                            callback.accept(new RecoveryOutcome(
                                    RecoveryStatus.PENDING_STILL_PRESENT, null, rec, "Submission remains pending.", 0));
                            return;
                        }
                        if (outcome.isCompleted()) {
                            callback.accept(new RecoveryOutcome(
                                    RecoveryStatus.COMPLETED, outcome.result, null, "", 200));
                            return;
                        }
                        if (outcome.state == EveExamModels.PendingSubmitState.AUTH_REQUIRED) {
                            callback.accept(new RecoveryOutcome(
                                    RecoveryStatus.AUTH_REQUIRED, null, rec, outcome.errorMessage, outcome.httpStatus));
                            return;
                        }
                        if (outcome.state == EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED) {
                            callback.accept(new RecoveryOutcome(
                                    RecoveryStatus.REJECTED, null, rec, outcome.errorMessage, outcome.httpStatus));
                            return;
                        }
                        callback.accept(new RecoveryOutcome(
                                RecoveryStatus.PENDING_STILL_PRESENT, null, rec, outcome.errorMessage, outcome.httpStatus));
                    });
        });
    }

    public int getPendingSubmitCount() {
        String ownerUid = getCurrentOwnerUid();
        if (ownerUid.isEmpty()) return 0;
        int count = 0;
        for (EveExamModels.PendingSubmitRecord rec : storage().listPendingSubmitRecordsForOwner(ownerUid)) {
            if (rec.state != EveExamModels.PendingSubmitState.COMPLETED) {
                count++;
            }
        }
        return count;
    }

    public int getQuarantinedLegacyPendingCount() {
        return storage().listLegacyUnboundPendingSubmits().size();
    }

    public void flushPendingSubmits(@Nullable ApiCallback<Integer> callback) {
        flushPendingSubmits(false, callback);
    }

    public void flushPendingSubmits(boolean forceIgnoreBackoff, @Nullable ApiCallback<Integer> callback) {
        final ApiCallback<Integer> safeCb = callback != null ? callback : (count, err) -> {};
        final int capturedAccount = UserConfig.selectedAccount;
        final String capturedOwnerUid = resolveOwnerUidForAccount(capturedAccount);
        final long capturedGeneration = resolveAccountGeneration(capturedAccount);
        final EveStorage capturedStorage = storageForAccount(capturedAccount);
        if (capturedOwnerUid.isEmpty()) {
            postComplete(safeCb, 0, "");
            return;
        }
        final String flushKey = capturedAccount + ":" + capturedOwnerUid;
        if (!flushInFlightOwners.add(flushKey)) {
            postComplete(safeCb, 0, "");
            return;
        }
        final List<EveExamModels.PendingSubmitRecord> pending =
                capturedStorage.listPendingSubmitRecordsForOwner(capturedOwnerUid);
        if (pending.isEmpty()) {
            flushInFlightOwners.remove(flushKey);
            postComplete(safeCb, 0, "");
            return;
        }
        final long now = System.currentTimeMillis();
        final List<EveExamModels.PendingSubmitRecord> eligible = new ArrayList<>();
        for (EveExamModels.PendingSubmitRecord rec : pending) {
            if (rec == null || !capturedOwnerUid.equals(rec.ownerUid) || rec.clientAttemptId.isEmpty()) continue;
            if (rec.state == EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED
                    || rec.state == EveExamModels.PendingSubmitState.COMPLETED) {
                continue;
            }
            if (!forceIgnoreBackoff && rec.state == EveExamModels.PendingSubmitState.RETRYABLE_FAILURE) {
                if (rec.retryCount >= MAX_SUBMIT_RETRY_ATTEMPTS || rec.nextRetryAtMs > now) {
                    continue;
                }
            }
            if (!forceIgnoreBackoff && rec.state == EveExamModels.PendingSubmitState.AUTH_REQUIRED) {
                continue;
            }
            eligible.add(rec);
            if (eligible.size() >= MAX_FLUSH_BATCH_SIZE) {
                break;
            }
        }
        if (eligible.isEmpty()) {
            flushInFlightOwners.remove(flushKey);
            postComplete(safeCb, 0, "");
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(eligible.size());
        final java.util.concurrent.atomic.AtomicInteger flushed = new java.util.concurrent.atomic.AtomicInteger(0);
        for (EveExamModels.PendingSubmitRecord rec : eligible) {
            if (!isSameAccountAndOwnerAndGeneration(capturedAccount, capturedOwnerUid, capturedGeneration)) {
                if (remaining.decrementAndGet() == 0) {
                    flushInFlightOwners.remove(flushKey);
                    postComplete(safeCb, flushed.get(), "");
                }
                continue;
            }
            executePendingRecordSubmit(capturedAccount, capturedGeneration, capturedStorage, rec, true, outcome -> {
                if (outcome != null && outcome.isCompleted()) {
                    flushed.incrementAndGet();
                }
                if (remaining.decrementAndGet() == 0) {
                    flushInFlightOwners.remove(flushKey);
                    postComplete(safeCb, flushed.get(), "");
                }
            });
        }
    }

    // -------------------------------------------------------------------------
    // Pack 10B: Offline Mock Download (NO answer keys stored locally!)
    // -------------------------------------------------------------------------

    public boolean hasOfflineTest(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return false;
        String cleanKey = attemptKey.trim();
        int activeAccount = UserConfig.selectedAccount;
        Set<String> cached = cachedOfflineTestKeys;
        if (cached != null && cachedOfflineTestAccount == activeAccount) {
            return cached.contains(cleanKey);
        }
        Set<String> loaded = listOfflineTestKeys();
        return loaded.contains(cleanKey);
    }

    @NonNull
    public java.util.Set<String> listOfflineTestKeys() {
        int activeAccount = UserConfig.selectedAccount;
        Set<String> cached = cachedOfflineTestKeys;
        if (cached != null && cachedOfflineTestAccount == activeAccount) {
            return cached;
        }
        EveStorage s = storage();
        Set<String> loaded = new HashSet<>(s.listOfflineTestKeys());
        Set<String> unmod = Collections.unmodifiableSet(loaded);
        cachedOfflineTestKeys = unmod;
        cachedOfflineTestAccount = activeAccount;
        return unmod;
    }

    public void removeOfflineTest(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return;
        storage().deleteOfflineTest(attemptKey.trim());
        cachedOfflineTestKeys = null;
    }

    public static JSONObject buildOfflineBundleJson(
            @NonNull String attemptKey,
            @NonNull String sourceExamId,
            @NonNull String generatedTestId,
            @NonNull JSONObject detailData,
            int fallbackTimeLimitMinutes,
            boolean fallbackOmrFifthOption,
            long downloadedAtMs) throws org.json.JSONException {
        JSONArray qArr = detailData.optJSONArray("questions");
        if (qArr == null || qArr.length() == 0) {
            throw new IllegalStateException("No questions available to download for this test.");
        }
        EveExamModels.EffectiveMarkingRules parsedRules = parseEffectiveMarkingRules(detailData.optJSONObject("markingRules"));
        if (parsedRules != null && parsedRules.malformed) {
            throw new IllegalStateException("This test has invalid marking rules and cannot be downloaded right now.");
        }
        boolean omrEnabled;
        boolean hasOmr = parsedRules != null && parsedRules.hasOmrFifthOptionEnabled;
        if (hasOmr) {
            omrEnabled = parsedRules.omrFifthOptionEnabled;
        } else if (detailData.has("omrFifthOptionEnabled") && !detailData.isNull("omrFifthOptionEnabled")) {
            Boolean topOmr = readStrictJsonBoolean(detailData, "omrFifthOptionEnabled");
            omrEnabled = topOmr != null ? topOmr : fallbackOmrFifthOption;
            hasOmr = topOmr != null;
        } else {
            omrEnabled = fallbackOmrFifthOption;
        }
        if (detailData.has("omrFifthOptionEnabled") && !detailData.isNull("omrFifthOptionEnabled") && parsedRules != null && parsedRules.hasOmrFifthOptionEnabled) {
            Boolean topOmr = readStrictJsonBoolean(detailData, "omrFifthOptionEnabled");
            if (topOmr != null && topOmr != parsedRules.omrFifthOptionEnabled) {
                throw new IllegalStateException("This test has conflicting OMR marking rules and cannot be downloaded right now.");
            }
        }

        JSONArray sanitized = new JSONArray();
        for (int i = 0; i < qArr.length(); i++) {
            JSONObject q = qArr.optJSONObject(i);
            if (q == null) continue;
            JSONObject clean = new JSONObject();
            String qId = cleanOptString(q, "id", generatedTestId.trim() + "_" + i);
            clean.put("id", qId);
            clean.put("examId", cleanOptString(q, "examId", sourceExamId));
            clean.put("questionText", firstNonEmpty(q, "questionText", "question_text"));
            clean.put("questionTextHi", firstNonEmpty(q, "questionTextHi", "question_text_hi"));
            clean.put("optionA", firstNonEmpty(q, "optionA", "option_a"));
            clean.put("optionB", firstNonEmpty(q, "optionB", "option_b"));
            clean.put("optionC", firstNonEmpty(q, "optionC", "option_c"));
            clean.put("optionD", firstNonEmpty(q, "optionD", "option_d"));
            clean.put("optionAHi", firstNonEmpty(q, "optionAHi", "option_a_hi"));
            clean.put("optionBHi", firstNonEmpty(q, "optionBHi", "option_b_hi"));
            clean.put("optionCHi", firstNonEmpty(q, "optionCHi", "option_c_hi"));
            clean.put("optionDHi", firstNonEmpty(q, "optionDHi", "option_d_hi"));
            clean.put("topic", cleanOptString(q, "topic", ""));
            String imgUrl = firstNonEmpty(q, "imageUrl", "image_url");
            if (!imgUrl.isEmpty()) {
                clean.put("imageUrl", imgUrl);
            }
            sanitized.put(clean);
        }
        if (sanitized.length() == 0) {
            throw new IllegalStateException("No questions available to download for this test.");
        }

        ResolvedDuration dur = resolveDurationFromPayload(detailData, parsedRules, fallbackTimeLimitMinutes);
        int extraMinutesForE = 0;
        if (omrEnabled) {
            if (parsedRules != null && parsedRules.hasExtraMinutesForE) {
                extraMinutesForE = Math.max(0, parsedRules.extraMinutesForE);
            } else if (detailData.has("extraMinutesForE") && !detailData.isNull("extraMinutesForE")) {
                extraMinutesForE = Math.max(0, detailData.optInt("extraMinutesForE", 0));
            }
        }

        JSONObject bundle = new JSONObject();
        bundle.put("bundleVersion", 2);
        bundle.put("attemptKey", attemptKey.trim());
        bundle.put("sourceExamId", sourceExamId.trim());
        bundle.put("generatedTestId", generatedTestId.trim());
        bundle.put("timeLimitSeconds", dur.effectiveTimeLimitSeconds);
        bundle.put("baseTimeLimitMinutes", dur.baseTimeLimitMinutes);
        bundle.put("effectiveTimeLimitMinutes", dur.effectiveTimeLimitMinutes);
        bundle.put("effectiveTimeLimitSeconds", dur.effectiveTimeLimitSeconds);
        bundle.put("hasEffectiveTimeLimit", dur.hasEffectiveTimeLimit);
        bundle.put("omrFifthOptionEnabled", omrEnabled);
        bundle.put("extraMinutesForE", extraMinutesForE);
        if (parsedRules != null) {
            bundle.put("marksPerQuestion", parsedRules.getMarksPerQuestion());
            bundle.put("wrongPenaltyText", parsedRules.wrongPenaltyText);
            bundle.put("blankPenaltyText", parsedRules.blankPenaltyText);
            bundle.put("explicitEPenaltyText", parsedRules.explicitEPenaltyText);
            bundle.put("disqualifyBlankPct", parsedRules.hasDisqualifyBlankPct ? parsedRules.disqualifyBlankPct : 10.0);
            JSONObject mrJson = parsedRules.toJson();
            if (hasOmr && !mrJson.has("omrFifthOptionEnabled")) {
                mrJson.put("omrFifthOptionEnabled", omrEnabled);
            }
            bundle.put("markingRules", mrJson);
        } else if (hasOmr) {
            JSONObject mrJson = new JSONObject();
            mrJson.put("omrFifthOptionEnabled", omrEnabled);
            mrJson.put("extraMinutesForE", extraMinutesForE);
            bundle.put("markingRules", mrJson);
        }
        bundle.put("downloadedAtMs", downloadedAtMs);
        bundle.put("questions", sanitized);
        return bundle;
    }

    public void downloadTestForOffline(
            @NonNull String attemptKey,
            @NonNull String sourceExamId,
            @NonNull String generatedTestId,
            int fallbackTimeLimitMinutes,
            boolean fallbackOmrFifthOption,
            @NonNull ApiCallback<Integer> callback) {
        if (generatedTestId.trim().isEmpty()) {
            postComplete(callback, null, "Test cannot be downloaded right now.");
            return;
        }
        withFreshToken(callback, token -> {
            JSONObject detailRoot = backendClient.getJsonRoot("/api/generated-tests/" + urlEncode(generatedTestId.trim()), token);
            JSONObject detailData = detailRoot != null ? detailRoot.optJSONObject("data") : null;
            if (detailData == null) {
                throw new IllegalStateException("No questions available to download for this test.");
            }
            JSONObject bundle = buildOfflineBundleJson(
                    attemptKey,
                    sourceExamId,
                    generatedTestId,
                    detailData,
                    fallbackTimeLimitMinutes,
                    fallbackOmrFifthOption,
                    System.currentTimeMillis());
            JSONArray savedQuestions = bundle.optJSONArray("questions");
            storage().saveOfflineTest(attemptKey.trim(), bundle.toString());
            cachedOfflineTestKeys = null;
            postComplete(callback, savedQuestions != null ? savedQuestions.length() : 0, "");
        });
    }

    @Nullable
    public EveExamModels.StartAttemptResult loadOfflineStartResult(
            @Nullable String attemptKey,
            @Nullable String fallbackExamId,
            @Nullable String fallbackTestId) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return null;
        String cleanKey = attemptKey.trim();
        String raw = storage().loadOfflineTest(cleanKey);
        if (raw.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(raw);
            String examId = root.optString("sourceExamId", fallbackExamId != null ? fallbackExamId : "");
            String testId = root.optString("generatedTestId", fallbackTestId != null ? fallbackTestId : "");
            List<EveExamModels.TestQuestion> qs = parseQuestionsArray(root.optJSONArray("questions"), examId, testId);
            if (qs.isEmpty()) return null;

            EveExamModels.EffectiveMarkingRules parsedRules = parseEffectiveMarkingRules(root.optJSONObject("markingRules"));
            boolean omr = parsedRules != null && parsedRules.hasOmrFifthOptionEnabled
                    ? parsedRules.omrFifthOptionEnabled
                    : root.optBoolean("omrFifthOptionEnabled", false);
            int extraMinE = omr
                    ? Math.max(0, parsedRules != null && parsedRules.hasExtraMinutesForE ? parsedRules.extraMinutesForE : root.optInt("extraMinutesForE", 0))
                    : 0;
            double mpq = parsedRules != null && parsedRules.hasMarksPerQuestion
                    ? parsedRules.getMarksPerQuestion()
                    : root.optDouble("marksPerQuestion", 1.0);
            if (Double.isNaN(mpq) || Double.isInfinite(mpq) || mpq <= 0.0) mpq = 1.0;
            String wrongText = parsedRules != null && parsedRules.hasWrongPenalty
                    ? parsedRules.wrongPenaltyText
                    : cleanOptString(root, "wrongPenaltyText", "0");
            String blankText = parsedRules != null && parsedRules.hasBlankPenalty
                    ? parsedRules.blankPenaltyText
                    : cleanOptString(root, "blankPenaltyText", "0");
            String explicitEText = parsedRules != null && parsedRules.hasExplicitEPenalty
                    ? parsedRules.explicitEPenaltyText
                    : cleanOptString(root, "explicitEPenaltyText", "0");
            double dqPct = parsedRules != null && parsedRules.hasDisqualifyBlankPct
                    ? parsedRules.disqualifyBlankPct
                    : root.optDouble("disqualifyBlankPct", 10.0);

            // Legacy v1 offline bundle without nested markingRules: reconstruct presence flags truthfully.
            if (parsedRules == null) {
                boolean hasOmr = root.has("omrFifthOptionEnabled") && !root.isNull("omrFifthOptionEnabled");
                boolean hasExtra = root.has("extraMinutesForE") && !root.isNull("extraMinutesForE");
                boolean hasMpq = root.has("marksPerQuestion") && !root.isNull("marksPerQuestion");
                boolean hasWrong = root.has("wrongPenaltyText") && !root.isNull("wrongPenaltyText");
                boolean hasBlank = root.has("blankPenaltyText") && !root.isNull("blankPenaltyText");
                boolean hasExplicitE = root.has("explicitEPenaltyText") && !root.isNull("explicitEPenaltyText");
                boolean hasDq = root.has("disqualifyBlankPct") && !root.isNull("disqualifyBlankPct");
                int[] mpqPair = hasMpq ? parseRatioFromText(String.valueOf(mpq), false) : null;
                int[] wrongPair = hasWrong ? parseRatioFromText(wrongText, true) : null;
                int[] blankPair = hasBlank ? parseRatioFromText(blankText, true) : null;
                int[] ePair = hasExplicitE ? parseRatioFromText(explicitEText, true) : null;
                parsedRules = new EveExamModels.EffectiveMarkingRules(
                        false, false, "",
                        0, false, 0.0, false,
                        mpqPair != null ? mpqPair[0] : 1, mpqPair != null ? mpqPair[1] : 1, mpqPair != null,
                        wrongPair != null ? wrongPair[0] : 0, wrongPair != null ? wrongPair[1] : 1, wrongText, wrongPair != null,
                        ePair != null ? ePair[0] : 0, ePair != null ? ePair[1] : 1, explicitEText, ePair != null,
                        blankPair != null ? blankPair[0] : 0, blankPair != null ? blankPair[1] : 1, blankText, blankPair != null,
                        omr, hasOmr,
                        extraMinE, hasExtra,
                        dqPct, hasDq);
            }

            ResolvedDuration dur = resolveDurationFromPayload(root, parsedRules, 0);
            int timeLimitSeconds;
            if (root.has("timeLimitSeconds") && !root.isNull("timeLimitSeconds")) {
                timeLimitSeconds = Math.max(0, root.optInt("timeLimitSeconds", 0));
            } else {
                timeLimitSeconds = dur.effectiveTimeLimitSeconds;
            }

            long nowWall = System.currentTimeMillis();
            long nowElapsed = 0L;
            try {
                nowElapsed = android.os.SystemClock.elapsedRealtime();
            } catch (Throwable ignored) {
            }

            // Reuse any existing owner-scoped pending or draft offline attempt identity & conservative timer state.
            String ownerUid = getCurrentOwnerUid();
            String offlineAttemptId = "";
            long startedAtWallMs = nowWall;
            int remainingSeconds = timeLimitSeconds;
            boolean hasRemaining = true;

            if (!ownerUid.isEmpty()) {
                EveExamModels.PendingSubmitRecord pending = storage().loadPendingSubmitRecord(ownerUid, cleanKey);
                if (pending != null && !pending.clientAttemptId.isEmpty()) {
                    offlineAttemptId = pending.clientAttemptId;
                    startedAtWallMs = pending.createdAtMs > 0L ? pending.createdAtMs : nowWall;
                    remainingSeconds = 0;
                } else {
                    String scopedDraftKey = buildDraftPrefsKey(ownerUid, cleanKey);
                    Context ctx = ApplicationLoader.applicationContext;
                    if (ctx != null && !scopedDraftKey.isEmpty()) {
                        String draftRaw = ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                                .getString(scopedDraftKey, "");
                        if (draftRaw != null && !draftRaw.trim().isEmpty()) {
                            JSONObject draftObj = new JSONObject(draftRaw);
                            String savedOwner = cleanOptString(draftObj, "ownerUid", "");
                            if (savedOwner.isEmpty() || ownerUid.equals(savedOwner)) {
                                String savedCid = cleanOptString(draftObj, "clientAttemptId", "");
                                if (!savedCid.isEmpty()) {
                                    offlineAttemptId = savedCid;
                                }
                                long savedStarted = draftObj.optLong("startedAtWallMs", 0L);
                                if (savedStarted > 0L) {
                                    startedAtWallMs = savedStarted;
                                }
                                if (draftObj.optBoolean("attemptFinalized", false)) {
                                    remainingSeconds = 0;
                                } else if (timeLimitSeconds > 0 && draftObj.has("remainingSeconds")) {
                                    remainingSeconds = EveTestPlayerFragment.computeConservativeRestoredRemainingSeconds(
                                            timeLimitSeconds,
                                            draftObj.optInt("remainingSeconds", timeLimitSeconds),
                                            draftObj.optLong("savedAtElapsedMs", 0L),
                                            nowElapsed,
                                            draftObj.optLong("savedAtWallMs", 0L),
                                            nowWall);
                                }
                            }
                        }
                    }
                }
            }

            if (offlineAttemptId.isEmpty()) {
                offlineAttemptId = "offline_" + nowWall + "_" + java.util.UUID.randomUUID().toString().substring(0, 8);
            }
            return new EveExamModels.StartAttemptResult(
                    false,
                    "",
                    offlineAttemptId,
                    startedAtWallMs,
                    timeLimitSeconds,
                    timeLimitSeconds <= 0 ? 0 : remainingSeconds,
                    hasRemaining,
                    qs,
                    omr,
                    extraMinE,
                    mpq,
                    wrongText,
                    blankText,
                    dqPct,
                    parsedRules,
                    dur.baseTimeLimitMinutes,
                    dur.effectiveTimeLimitMinutes,
                    dur.hasEffectiveTimeLimit ? dur.effectiveTimeLimitSeconds : timeLimitSeconds,
                    dur.hasEffectiveTimeLimit
            );
        } catch (Throwable t) {
            FileLog.e("EveExamRepository: loadOfflineStartResult failed", t);
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Pack 10B: Tutor Mode Instant Answer Check (Topic-Wise & PYQ only)
    // -------------------------------------------------------------------------

    public void checkTutorAnswer(
            @NonNull String attemptKey,
            @NonNull String generatedTestId,
            @NonNull String questionId,
            @NonNull String selectedAnswer,
            @NonNull ApiCallback<EveExamModels.TutorCheckResult> callback) {
        final int account = UserConfig.selectedAccount;
        checkTutorAnswer(
                account,
                resolveOwnerUidForAccount(account),
                resolveAccountGeneration(account),
                attemptKey,
                generatedTestId,
                null,
                questionId,
                selectedAnswer,
                callback);
    }

    public void checkTutorAnswer(
            int expectedAccountSlot,
            @Nullable String expectedOwnerUid,
            long expectedAccountGeneration,
            @NonNull String attemptKey,
            @NonNull String generatedTestId,
            @Nullable String sessionInstanceId,
            @NonNull String questionId,
            @NonNull String selectedAnswer,
            @NonNull ApiCallback<EveExamModels.TutorCheckResult> callback) {
        final String cleanOwner = expectedOwnerUid != null ? expectedOwnerUid.trim() : "";
        final String cleanSessionInstance = sessionInstanceId != null ? sessionInstanceId.trim() : "";
        if (expectedAccountSlot < 0 || cleanOwner.isEmpty()
                || !isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
            postComplete(callback, null, "Account changed. Please reopen this test.");
            return;
        }
        EveAuthManager.getInstance().ensureStudentToken(expectedAccountSlot, false, (token, errorMessage) -> {
            if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                return;
            }
            if (token == null || token.trim().isEmpty()) {
                postComplete(callback, null, errorMessage != null && !errorMessage.isEmpty()
                        ? errorMessage : "Sign in required to check this answer.");
                return;
            }
            ioExecutor.execute(() -> {
                if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                    return;
                }
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("examId", attemptKey);
                    payload.put("generatedTestId", generatedTestId);
                    payload.put("questionId", questionId);
                    payload.put("selectedAnswer", selectedAnswer);
                    if (!cleanSessionInstance.isEmpty()) {
                        payload.put("sessionInstanceId", cleanSessionInstance);
                    }
                    JSONObject root = backendClient.postJsonRootWithSessionInstance(
                            "/api/attempts/tutor-check", token, cleanSessionInstance, payload);
                    JSONObject d = root != null ? root.optJSONObject("data") : null;
                    if (d == null) {
                        throw new IllegalStateException("Empty tutor check response.");
                    }
                    if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                        return;
                    }
                    EveExamModels.TutorCheckResult parsed = new EveExamModels.TutorCheckResult(
                            d.optString("questionId", questionId),
                            d.optString("selectedAnswer", selectedAnswer),
                            d.optString("correctAnswer", ""),
                            d.optBoolean("isCorrect", false),
                            d.optBoolean("explanationsLocked", false),
                            d.optString("explanation", ""),
                            d.optString("explanationHi", ""),
                            d.optString("explanationImageUrl", "")
                    );
                    postComplete(callback, parsed, "");
                } catch (Throwable t) {
                    if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                        return;
                    }
                    String err = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                            ? t.getMessage().trim() : "Could not check answer right now.";
                    postComplete(callback, null, err);
                }
            });
        });
    }

    // -------------------------------------------------------------------------
    // Pack 10B: Answer-Change Tracker Persistence (first pick per questionId)
    // -------------------------------------------------------------------------

    public void saveFirstAnswerPicks(@Nullable String idOrKey, @Nullable Map<String, String> firstPicks) {
        final int account = UserConfig.selectedAccount;
        saveFirstAnswerPicksForIdentity(
                account,
                resolveOwnerUidForAccount(account),
                resolveAccountGeneration(account),
                storageForAccount(account),
                idOrKey,
                firstPicks);
    }

    public void saveFirstAnswerPicksForIdentity(
            int expectedAccountSlot,
            @Nullable String expectedOwnerUid,
            long expectedAccountGeneration,
            @Nullable EveStorage explicitStorage,
            @Nullable String idOrKey,
            @Nullable Map<String, String> firstPicks) {
        if (idOrKey == null || idOrKey.trim().isEmpty() || firstPicks == null || firstPicks.isEmpty()) {
            return;
        }
        final String cleanOwner = expectedOwnerUid != null ? expectedOwnerUid.trim() : "";
        if (expectedAccountSlot < 0 || cleanOwner.isEmpty()) {
            return;
        }
        if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
            return;
        }
        final String cleanId = idOrKey.trim();
        final EveStorage capturedStorage = explicitStorage != null ? explicitStorage : storageForAccount(expectedAccountSlot);
        final Map<String, String> snapshot = new HashMap<>(firstPicks);
        capturedStorage.runOnStorageQueue(() -> {
            if (!isSameAccountAndOwnerAndGeneration(expectedAccountSlot, cleanOwner, expectedAccountGeneration)) {
                return;
            }
            try {
                JSONObject obj = new JSONObject();
                for (Map.Entry<String, String> e : snapshot.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                        obj.put(e.getKey(), e.getValue());
                    }
                }
                capturedStorage.saveAnswerChanges(cleanId, obj.toString());
            } catch (Throwable t) {
                FileLog.e("EveExamRepository: saveFirstAnswerPicks failed", t);
            }
        });
    }

    @NonNull
    public Map<String, String> loadFirstAnswerPicks(@Nullable String attemptId, @Nullable String attemptKey) {
        String raw = "";
        if (attemptId != null && !attemptId.trim().isEmpty()) {
            raw = storage().loadAnswerChanges(attemptId.trim());
        }
        if (raw.trim().isEmpty() && attemptKey != null && !attemptKey.trim().isEmpty()) {
            raw = storage().loadAnswerChanges(attemptKey.trim());
        }
        if (raw.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            JSONObject obj = new JSONObject(raw);
            Map<String, String> out = new HashMap<>();
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = obj.optString(k, "").trim();
                if (!k.isEmpty() && !v.isEmpty()) {
                    out.put(k, v);
                }
            }
            return out;
        } catch (Throwable t) {
            FileLog.e("EveExamRepository: loadFirstAnswerPicks failed", t);
            return Collections.emptyMap();
        }
    }
}
