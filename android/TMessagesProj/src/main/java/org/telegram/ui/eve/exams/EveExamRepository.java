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

    private EveStorage storage() {
        return overrideStorage != null ? overrideStorage : EveStorage.getInstance(UserConfig.selectedAccount);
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
        lastSuccessLoadMs = 0L;
        lastChannelSummarySuccessMs = 0L;
        lastSeenAnnouncementMsCache = 0L;
        diskHydrated = false;
        catalogHydrated = false;
        cachedTestsJson = null;
        currentResult = new EveExamModels.ExamCatalogResult(EveExamModels.LoadState.LOADING, Collections.emptyList(), "");
        try {
            storage().clearAll();
        } catch (Throwable t) {
            EveErrorReporter.report("EveExamRepository", "invalidateAllCaches clear failed", t);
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
                parsed = new EveExamModels.StartAttemptResult(
                        false,
                        parsed.completedAttemptId,
                        parsed.clientAttemptId,
                        parsed.startedAtMs,
                        parsed.timeLimitSeconds,
                        parsed.remainingSeconds,
                        fallbackQs,
                        parsed.omrFifthOptionEnabled,
                        parsed.extraMinutesForE,
                        parsed.marksPerQuestion,
                        parsed.wrongPenaltyText,
                        parsed.blankPenaltyText,
                        parsed.disqualifyBlankPct
                );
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
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        final String cleanKey = attemptKey.trim();
        markSessionPaused(cleanKey);
        EveAuthManager.getInstance().ensureStudentToken(org.telegram.messenger.UserConfig.selectedAccount, false, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("examId", cleanKey);
                    backendClient.postJsonRoot("/api/attempts/pause", token, payload);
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
        withFreshToken(callback, token -> {
            EveAuthManager auth = EveAuthManager.getInstance();
            String displayName = auth.getCachedProfile() != null && !auth.getCachedProfile().displayName.trim().isEmpty()
                    ? auth.getCachedProfile().displayName.trim()
                    : "Student";
            JSONObject payload = new JSONObject();
            payload.put("examId", attemptKey);
            payload.put("examName", examName != null && !examName.trim().isEmpty() ? examName : "Test");
            payload.put("category", category != null ? category : "General");
            payload.put("displayName", displayName);
            payload.put("clientAttemptId", clientAttemptId != null ? clientAttemptId : "");
            payload.put("sessionInstanceId", clientAttemptId != null ? clientAttemptId : "");
            payload.put("answers", answersPayload != null ? answersPayload : new JSONArray());
            // Durable offline-safe queue: persist BEFORE network POST, clear ONLY after server 200 confirmation.
            if (attemptKey != null && !attemptKey.trim().isEmpty()) {
                storage().savePendingSubmit(attemptKey.trim(), payload.toString());
            }
            JSONObject root = backendClient.postJsonRoot("/api/attempts/submit", token, payload);
            if (attemptKey != null && !attemptKey.trim().isEmpty()) {
                storage().clearPendingSubmit(attemptKey.trim());
            }
            parsedMemoryCache.remove("leaderboard_overall");
            storage().invalidateLeaderboard("overall");
            if (attemptKey != null && !attemptKey.trim().isEmpty()) {
                String cleanKey = attemptKey.trim();
                parsedMemoryCache.remove("leaderboard_" + cleanKey);
                storage().invalidateLeaderboard(cleanKey);
                int sep = cleanKey.indexOf("__");
                if (sep > 0) {
                    String baseId = cleanKey.substring(0, sep);
                    parsedMemoryCache.remove("leaderboard_" + baseId);
                    storage().invalidateLeaderboard(baseId);
                }
            }
            JSONObject rawAttemptData = root.optJSONObject("data");
            EveExamModels.AttemptResult result = parseAttemptResult(
                    rawAttemptData,
                    attemptKey,
                    examName,
                    category,
                    displayName
            );
            if (result != null && attemptKey != null && !attemptKey.trim().isEmpty()) {
                recentSubmittedAttempts.put(attemptKey.trim(), result);
                storage().upsertAttempt(result, rawAttemptData);
                storage().clearSyncVersion();
                markSessionCleared(attemptKey);
            }
            postComplete(callback, result, "");
        });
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
        return mergeRecentAttempts(hydrateAttemptHistoryFromDisk());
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
        loadAttemptHistory((list, err) -> {
            if (!err.isEmpty()) {
                callback.onComplete(null, err);
                return;
            }
            if (list != null) {
                for (EveExamModels.AttemptResult item : list) {
                    if (attemptId != null && attemptId.equals(item.attemptId)) {
                        callback.onComplete(item, "");
                        return;
                    }
                }
            }
            callback.onComplete(null, "Submitted result not found.");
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
        storage().upsertSession(summary);
        storage().clearSyncVersion();
    }

    private void markSessionCleared(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        sessionsGeneration.incrementAndGet();
        recentlyClearedSessions.add(cleanKey);
        recentActiveSessions.remove(cleanKey);
        storage().deleteSession(cleanKey);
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
        clearLocalDraft(cleanKey);
    }

    public void clearLocalDraft(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return;
        }
        String cleanKey = attemptKey.trim();
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                        .edit()
                        .remove("draft_" + cleanKey)
                        .apply();
            }
        } catch (Throwable ignored) {
        }
    }

    @NonNull
    private Map<String, EveExamModels.AttemptSessionSummary> getLocalDraftSessions() {
        Map<String, EveExamModels.AttemptSessionSummary> out = new LinkedHashMap<>();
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
                if (key == null || !key.startsWith("draft_")) {
                    continue;
                }
                String attemptKey = key.substring("draft_".length()).trim();
                if (attemptKey.isEmpty() || !(entry.getValue() instanceof String)) {
                    continue;
                }
                String raw = ((String) entry.getValue()).trim();
                if (raw.isEmpty()) {
                    continue;
                }
                try {
                    JSONObject obj = new JSONObject(raw);
                    String cid = cleanOptString(obj, "clientAttemptId", "");
                    out.put(attemptKey, new EveExamModels.AttemptSessionSummary(
                            attemptKey,
                            "PAUSED",
                            0L,
                            0,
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
            for (String key : all.keySet()) {
                if (key == null || !key.startsWith("draft_")) {
                    continue;
                }
                String attemptKey = key.substring("draft_".length()).trim();
                if (!attemptKey.isEmpty() && !serverSessions.containsKey(attemptKey) && !recentActiveSessions.containsKey(attemptKey)) {
                    if (editor == null) {
                        editor = prefs.edit();
                    }
                    editor.remove(key);
                }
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

    private <T> void withFreshTokenInternal(ApiCallback<T> callback, TokenTask task, boolean allowRetryOn401) {
        final int account = org.telegram.messenger.UserConfig.selectedAccount;
        EveAuthManager.getInstance().ensureStudentToken(account, !allowRetryOn401, (token, errorMessage) -> {
            if (token == null || token.trim().isEmpty()) {
                String msg = (errorMessage != null && !errorMessage.trim().isEmpty())
                        ? errorMessage
                        : "Could not verify EVE Cloud session.";
                postComplete(callback, null, msg);
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    task.execute(token);
                } catch (EveBackendClient.BackendException be) {
                    if (be.unauthorized && allowRetryOn401) {
                        withFreshTokenInternal(callback, task, false);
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

    public static EveExamModels.StartAttemptResult parseStartAttemptResult(JSONObject data, String fallbackExamId) {
        if (data == null) {
            return new EveExamModels.StartAttemptResult(false, "", "", 0L, 0, 0, Collections.emptyList());
        }
        boolean alreadySubmitted = data.optBoolean("alreadySubmitted", false);
        String completedAttemptId = data.optString("completedAttemptId", "");
        String clientAttemptId = data.optString("clientAttemptId", "");
        long startedAt = data.optLong("startedAt", 0L);
        int timeLimit = data.optInt("timeLimitSeconds", 0);
        int remaining = data.optInt("remainingSeconds", timeLimit);
        List<EveExamModels.TestQuestion> questions = parseQuestionsArray(data.optJSONArray("questions"), fallbackExamId, "");
        JSONObject mr = data.optJSONObject("markingRules");
        boolean omrEnabled = data.optBoolean("omrFifthOptionEnabled",
                mr != null && mr.optBoolean("omrFifthOptionEnabled", false));
        int extraMinutesForE = data.optInt("extraMinutesForE",
                mr != null ? mr.optInt("extraMinutesForE", 0) : 0);
        int mpqNum = mr != null ? mr.optInt("marksPerQuestionNum", 1) : 1;
        int mpqDen = mr != null ? mr.optInt("marksPerQuestionDen", 1) : 1;
        double mpq = mpqDen > 0 ? ((double) mpqNum / (double) mpqDen) : 1.0;
        if (mpq <= 0.0) {
            mpq = 1.0;
        }
        String wrongText = mr != null ? firstNonEmpty(mr, "wrongPenaltyText", "") : "0";
        String blankText = mr != null ? firstNonEmpty(mr, "blankPenaltyText", "") : "0";
        double disqualifyBlankPct = mr != null ? mr.optDouble("disqualifyBlankPct", 10.0) : 10.0;
        return new EveExamModels.StartAttemptResult(
                alreadySubmitted,
                completedAttemptId,
                clientAttemptId,
                startedAt,
                timeLimit,
                remaining,
                questions,
                omrEnabled,
                extraMinutesForE,
                mpq,
                wrongText,
                blankText,
                disqualifyBlankPct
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
        JSONObject mr = data.optJSONObject("markingRulesSnapshot");
        int mpqNum = mr != null ? mr.optInt("marksPerQuestionNum", 1) : 1;
        int mpqDen = mr != null ? mr.optInt("marksPerQuestionDen", 1) : 1;
        double mpq = mpqDen > 0 ? ((double) mpqNum / (double) mpqDen) : 1.0;
        if (mpq <= 0.0) {
            mpq = 1.0;
        }
        double defaultMax = mr != null ? mr.optDouble("totalMarks", total * mpq) : total * mpq;
        double maxScore = data.optDouble("maxScore", defaultMax);
        if (Double.isNaN(maxScore) || Double.isInfinite(maxScore) || maxScore <= 0.0) {
            maxScore = Math.max(1, total) * mpq;
        }
        double positiveTotal = data.optDouble("positiveTotal", correct * mpq);
        if (Double.isNaN(positiveTotal) || Double.isInfinite(positiveTotal)) {
            positiveTotal = correct * mpq;
        }
        double wrongPenaltyTotal = data.optDouble("wrongPenaltyTotal", 0.0);
        if (Double.isNaN(wrongPenaltyTotal) || Double.isInfinite(wrongPenaltyTotal)) {
            wrongPenaltyTotal = 0.0;
        }
        double blankPenaltyTotal = data.optDouble("blankPenaltyTotal", 0.0);
        if (Double.isNaN(blankPenaltyTotal) || Double.isInfinite(blankPenaltyTotal)) {
            blankPenaltyTotal = 0.0;
        }
        int unattempted = data.optInt("unattempted", 0);
        int unmarkedCount = data.optInt("unmarkedCount", unattempted);
        int explicitECount = data.optInt("explicitECount", 0);
        boolean disqualifiedBlankRule = data.optBoolean("disqualifiedBlankRule", false);
        boolean omrEnabled = mr != null && mr.optBoolean("omrFifthOptionEnabled", false);
        double dqPct = mr != null ? mr.optDouble("disqualifyBlankPct", 10.0) : 10.0;
        String wrongText = mr != null ? firstNonEmpty(mr, "wrongPenaltyText", "") : "0";
        String blankText = mr != null ? firstNonEmpty(mr, "blankPenaltyText", "") : "0";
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
                percentileReady && percentile != null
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
                    obj.optInt("timeLimitMinutes", obj.optInt("time_limit_minutes", 0)),
                    firstNonEmpty(obj, "reviewStatus", ""),
                    firstNonEmpty(obj, "difficulty", ""),
                    firstNonEmpty(obj, "difficultyMode", firstNonEmpty(obj, "difficulty_mode", "")),
                    obj.optBoolean("hasCustomAvatar", obj.optBoolean("has_custom_avatar", false)),
                    firstNonEmpty(obj, "avatarSource", firstNonEmpty(obj, "avatar_source", "default"))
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
        if (attemptKey == null || attemptKey.trim().isEmpty()) return false;
        return !storage().loadPendingSubmit(attemptKey.trim()).trim().isEmpty();
    }

    public int getPendingSubmitCount() {
        return storage().listPendingSubmits().size();
    }

    public void flushPendingSubmits(@Nullable ApiCallback<Integer> callback) {
        Map<String, String> pending = storage().listPendingSubmits();
        if (pending.isEmpty()) {
            if (callback != null) {
                postComplete(callback, 0, "");
            }
            return;
        }
        ApiCallback<Integer> safeCb = callback != null ? callback : (count, err) -> {};
        withFreshToken(safeCb, token -> {
            int flushed = 0;
            for (Map.Entry<String, String> entry : pending.entrySet()) {
                String aKey = entry.getKey();
                String rawJson = entry.getValue();
                if (aKey == null || rawJson == null || rawJson.trim().isEmpty()) continue;
                try {
                    JSONObject payload = new JSONObject(rawJson);
                    JSONObject root = backendClient.postJsonRoot("/api/attempts/submit", token, payload);
                    JSONObject rawData = root != null ? root.optJSONObject("data") : null;
                    // Clear durable pending submit ONLY after confirmed server 200 response.
                    storage().clearPendingSubmit(aKey);
                    EveExamModels.AttemptResult parsed = parseAttemptResult(
                            rawData,
                            aKey,
                            payload.optString("examName", "Mock Test"),
                            payload.optString("category", "General"),
                            payload.optString("displayName", "Student"));
                    if (parsed != null) {
                        recentSubmittedAttempts.put(aKey, parsed);
                        storage().upsertAttempt(parsed, rawData);
                        storage().clearSyncVersion();
                        markSessionCleared(aKey);
                    }
                    flushed++;
                } catch (Throwable ignored) {
                    // Keep pending payload intact for next retry cycle.
                }
            }
            postComplete(safeCb, flushed, "");
        });
    }

    // -------------------------------------------------------------------------
    // Pack 10B: Offline Mock Download (NO answer keys stored locally!)
    // -------------------------------------------------------------------------

    public boolean hasOfflineTest(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return false;
        return storage().hasOfflineTest(attemptKey.trim());
    }

    @NonNull
    public java.util.Set<String> listOfflineTestKeys() {
        return storage().listOfflineTestKeys();
    }

    public void removeOfflineTest(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return;
        storage().deleteOfflineTest(attemptKey.trim());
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
            JSONArray qArr = detailData != null ? detailData.optJSONArray("questions") : null;
            if (qArr == null || qArr.length() == 0) {
                throw new IllegalStateException("No questions available to download for this test.");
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
            int limitMin = detailData.optInt("timeLimitMinutes", fallbackTimeLimitMinutes);
            int timeLimitSeconds = Math.max(0, limitMin > 0 ? limitMin * 60 : fallbackTimeLimitMinutes * 60);
            JSONObject bundle = new JSONObject();
            bundle.put("attemptKey", attemptKey.trim());
            bundle.put("sourceExamId", sourceExamId.trim());
            bundle.put("generatedTestId", generatedTestId.trim());
            bundle.put("timeLimitSeconds", timeLimitSeconds);
            bundle.put("omrFifthOptionEnabled", fallbackOmrFifthOption);
            bundle.put("downloadedAtMs", System.currentTimeMillis());
            bundle.put("questions", sanitized);
            storage().saveOfflineTest(attemptKey.trim(), bundle.toString());
            postComplete(callback, sanitized.length(), "");
        });
    }

    @Nullable
    public EveExamModels.StartAttemptResult loadOfflineStartResult(
            @Nullable String attemptKey,
            @Nullable String fallbackExamId,
            @Nullable String fallbackTestId) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return null;
        String raw = storage().loadOfflineTest(attemptKey.trim());
        if (raw.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(raw);
            String examId = root.optString("sourceExamId", fallbackExamId != null ? fallbackExamId : "");
            String testId = root.optString("generatedTestId", fallbackTestId != null ? fallbackTestId : "");
            List<EveExamModels.TestQuestion> qs = parseQuestionsArray(root.optJSONArray("questions"), examId, testId);
            if (qs.isEmpty()) return null;
            int timeLimitSeconds = Math.max(0, root.optInt("timeLimitSeconds", 0));
            boolean omr = root.optBoolean("omrFifthOptionEnabled", false);
            String offlineAttemptId = "offline_" + System.currentTimeMillis() + "_"
                    + Integer.toHexString((attemptKey + "_" + Math.random()).hashCode());
            return new EveExamModels.StartAttemptResult(
                    false,
                    "",
                    offlineAttemptId,
                    System.currentTimeMillis(),
                    timeLimitSeconds,
                    timeLimitSeconds,
                    qs,
                    omr,
                    0,
                    1,
                    "0",
                    "0",
                    10.0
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
        withFreshToken(callback, token -> {
            JSONObject payload = new JSONObject();
            payload.put("examId", attemptKey);
            payload.put("generatedTestId", generatedTestId);
            payload.put("questionId", questionId);
            payload.put("selectedAnswer", selectedAnswer);
            JSONObject root = backendClient.postJsonRoot("/api/attempts/tutor-check", token, payload);
            JSONObject d = root != null ? root.optJSONObject("data") : null;
            if (d == null) {
                throw new IllegalStateException("Empty tutor check response.");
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
        });
    }

    // -------------------------------------------------------------------------
    // Pack 10B: Answer-Change Tracker Persistence (first pick per questionId)
    // -------------------------------------------------------------------------

    public void saveFirstAnswerPicks(@Nullable String idOrKey, @Nullable Map<String, String> firstPicks) {
        if (idOrKey == null || idOrKey.trim().isEmpty() || firstPicks == null || firstPicks.isEmpty()) {
            return;
        }
        try {
            JSONObject obj = new JSONObject();
            for (Map.Entry<String, String> e : firstPicks.entrySet()) {
                if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                    obj.put(e.getKey(), e.getValue());
                }
            }
            storage().saveAnswerChanges(idOrKey.trim(), obj.toString());
        } catch (Throwable t) {
            FileLog.e("EveExamRepository: saveFirstAnswerPicks failed", t);
        }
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
