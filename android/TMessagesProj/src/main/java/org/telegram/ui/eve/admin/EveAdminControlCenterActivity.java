package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveAuthCoordinator;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * EVE Admin Control Center organized cleanly into a compact Status card with a
 * read-only Maintenance indicator chip and 3 grouped Telegram Settings cards
 * (consolidated Content & Exams, People & Revenue, and Quality & System).
 *
 * <p>Scope note: Authoritative Android admin workflows live natively here.
 * The Cloudflare Worker Telegram Mini App ({@code /admin-miniapp}) stays
 * intentionally scoped to quick Owner emergency/status actions inside Telegram.
 */
public class EveAdminControlCenterActivity extends BaseFragment {

    public static final String PREFS_ADMIN_UI = "eve_admin_ui";
    public static final String KEY_LAST_PROMPT_EXAM_ID = "last_ai_prompt_exam_id";
    public static final String KEY_LAST_QUESTIONS_EXAM_ID = "last_questions_exam_id";

    private static final int ID_ADMIN_REFRESH = 1001;
    private static final int ID_ADMIN_SIGN_IN = 1002;
    private static final int ID_OWNER_STATUS_CARD = 1003;
    private static final int ID_STATUS_CHIP_ROW = 1004;
    private static final int ID_LIVE_OVERVIEW_CARD = 1010;

    // 1. Content
    private static final int ID_MOD_EXAMS = 1101;
    private static final int ID_MOD_BANNERS = 1104;
    private static final int ID_MOD_ANNOUNCEMENTS_QUIZZES = 1105;
    private static final int ID_MOD_TEST_REVIEW_QUEUE = 1107;
    private static final int ID_MOD_LEADERBOARD_APPEARANCE = 1108;

    // 2. People
    private static final int ID_MOD_STUDENTS = 1301;
    private static final int ID_MOD_ADMINS = 1302;

    // 3. Revenue
    private static final int ID_MOD_PREMIUM_HUB = 1501;

    // 4. Quality
    private static final int ID_MOD_REPORTS = 1601;
    private static final int ID_MOD_FEEDBACK = 1602;
    private static final int ID_MOD_CRASHES = 1603;
    private static final int ID_MOD_MODERATION_INBOX = 1604;

    // 5. System
    private static final int ID_MOD_INSIGHTS_SYSTEM = 1701;
    private static final int ID_MOD_API_USAGE = 1702;
    private static final int ID_MOD_APP_CONFIG = 1703;
    private static final int ID_MOD_AUDIT = 1704;
    private static final int ID_MOD_INCIDENTS_BOARD = 1705;

    private static final int MENU_GLOBAL_SEARCH = 1;
    private static final int BASE_SEARCH_STUDENT_ID = 2000;
    private static final int BASE_SEARCH_EXAM_ID = 3000;
    private static final int BASE_SEARCH_TEST_ID = 4000;
    private static final int BASE_SEARCH_QUESTION_ID = 5000;
    private static final int BASE_SEARCH_BROADCAST_ID = 6000;

    @NonNull
    public static List<String> getGroupedCategoryTitles() {
        return Arrays.asList("Content & Exams", "People & Revenue", "Quality & System");
    }

    @NonNull
    public static List<String> getOrderedModuleTitles() {
        return Arrays.asList(
                "Exams",
                "Pending Review",
                "Home Banners",
                "Announcements & Quizzes",
                "Leaderboard Appearance",
                "Students",
                "Admin Roles",
                "Premium",
                "Reported Questions",
                "Analytics & Health",
                "Audit Log"
        );
    }

    @NonNull
    public static List<EveAdminModels.AdminExamItem> sortAndFilterPromptExams(
            @Nullable List<EveAdminModels.AdminExamItem> exams,
            @Nullable String query,
            @Nullable String lastExamId) {
        List<EveAdminModels.AdminExamItem> matches = new ArrayList<>();
        if (exams == null || exams.isEmpty()) {
            return matches;
        }
        String q = query != null ? query.trim().toLowerCase(Locale.US) : "";
        String preferredId = lastExamId != null ? lastExamId.trim() : "";
        EveAdminModels.AdminExamItem preferredItem = null;
        for (EveAdminModels.AdminExamItem item : exams) {
            if (item == null) continue;
            String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(item.examName).toLowerCase(Locale.US);
            String category = item.category != null ? item.category.toLowerCase(Locale.US) : "";
            if (!q.isEmpty() && !plainName.contains(q) && !category.contains(q) && !item.id.toLowerCase(Locale.US).contains(q)) {
                continue;
            }
            if (!preferredId.isEmpty() && preferredId.equals(item.id)) {
                preferredItem = item;
            } else {
                matches.add(item);
            }
        }
        if (preferredItem != null) {
            matches.add(0, preferredItem);
        }
        return matches;
    }

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private final EveAdminRepository repo = EveAdminRepository.getInstance();

    private boolean destroyed;
    private boolean loading;
    private String loadError = "";
    private int lastHttpStatus;
    private int activeRequestSeq;
    private EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot> activeCallback;
    private EveAdminModels.DashboardSnapshot snapshot;
    private EveAdminModels.AppConfigModel appConfig;
    private String globalSearchQuery = "";
    private int globalSearchSeq = 0;
    private boolean globalSearchLoading = false;
    private String globalSearchError = "";
    private EveAdminModels.GlobalSearchResult globalSearchResult;
    private long lastAppConfigFetchUptimeMs = 0L;
    private final Runnable debouncedSearchRunnable = this::executeGlobalSearch;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::refreshDashboard);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> {
                refreshDashboard();
                loadLiveAppConfig(true);
            });

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) {
                simpleActionBar.closeSearchField();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        return super.onFragmentCreate();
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

        snapshot = repo.getCachedSnapshot();
        appConfig = repo.getCachedAppConfig();
        EveUserProfile cachedInit = EveAuthManager.getInstance().getCachedProfile();
        loading = snapshot == null && cachedInit == null;
        String initialSubtitle;
        if (snapshot != null && snapshot.adminProfile != null) {
            boolean owner = isOwnerProfile(snapshot.adminProfile, cachedInit);
            String titleLabel = owner ? "Owner" : snapshot.adminProfile.customTitle;
            initialSubtitle = titleLabel + " \u2022 " + snapshot.adminProfile.email;
        } else if (cachedInit != null && !TextUtils.isEmpty(cachedInit.email)) {
            initialSubtitle = (cachedInit.isOwner ? "Owner" : "Admin") + " \u2022 " + cachedInit.email;
        } else {
            initialSubtitle = "Admin Dashboard";
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                LocaleController.getString(R.string.EveAdminControlCenter),
                initialSubtitle,
                true,
                true,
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
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(
                    menu,
                    MENU_GLOBAL_SEARCH,
                    "Search students, exams, tests, questions...",
                    getResourceProvider(),
                    this::onGlobalSearchQueryChanged);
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
        appConfig = repo.getCachedAppConfig();
        EveAdminModels.DashboardSnapshot latestCached = repo.getCachedSnapshot();
        if (latestCached != null && latestCached != snapshot) {
            snapshot = latestCached;
            loading = false;
            updateHeaderSubtitle();
            updateList();
        }
        if (!initialRefreshGate.isWaitingForInitialTransition()) {
            if ((latestCached != null && latestCached.isStale) || repo.getCachedSnapshotAtMs() == 0L) {
                refreshDashboard();
            }
            loadLiveAppConfig(false);
        }
        autoSync.onResume();
    }

    private void loadLiveAppConfig(boolean force) {
        if (destroyed) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (!force && lastAppConfigFetchUptimeMs > 0L && (now - lastAppConfigFetchUptimeMs) < 10_000L) {
            return;
        }
        lastAppConfigFetchUptimeMs = now;
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel cfg) {
                        if (destroyed || cfg == null) return;
                        boolean changed = appConfig == null
                                || appConfig.maintenanceMode != cfg.maintenanceMode
                                || appConfig.maintenanceEndAt != cfg.maintenanceEndAt
                                || appConfig.minSupportedVersionCode != cfg.minSupportedVersionCode;
                        appConfig = cfg;
                        if (changed && listView != null && listView.adapter != null) {
                            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(EveAdminControlCenterActivity.this));
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        EveErrorReporter.reportAsyncFailure("EveAdminControlCenterActivity", "loadLiveAppConfig", message, httpStatus);
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));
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
        AndroidUtilities.cancelRunOnUIThread(debouncedSearchRunnable);
        autoSync.destroy();
        if (chrome != null && chrome.rootView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) chrome.rootView).destroyEmojiFields();
        }
        activeRequestSeq++;
        if (activeCallback != null) {
            repo.cancelDashboardCallback(activeCallback);
            activeCallback = null;
        }
        super.onFragmentDestroy();
    }

    private static boolean isOwnerProfile(
            @Nullable EveAdminModels.AdminProfile profile,
            @Nullable EveUserProfile cached) {
        if (profile != null) {
            return profile.isOwner || "Owner".equalsIgnoreCase(profile.customTitle);
        }
        return cached != null && cached.isOwner;
    }

    private void updateHeaderSubtitle() {
        if (simpleActionBar != null && snapshot != null && snapshot.adminProfile != null) {
            EveUserProfile cached = EveAuthManager.getInstance().getCachedProfile();
            boolean owner = isOwnerProfile(snapshot.adminProfile, cached);
            String titleLabel = owner ? "Owner" : snapshot.adminProfile.customTitle;
            simpleActionBar.setSubtitle(titleLabel + " \u2022 " + snapshot.adminProfile.email);
        }
    }

    private void refreshDashboard() {
        if (destroyed) {
            return;
        }
        final int requestSeq = ++activeRequestSeq;
        if (activeCallback != null) {
            repo.cancelDashboardCallback(activeCallback);
        }
        loadError = "";
        loading = snapshot == null || snapshot.adminProfile == null;
        if (loading) {
            updateList();
        }
        EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot> callback =
                new EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot>() {
                    @Override
                    public void onSuccess(EveAdminModels.DashboardSnapshot data) {
                        if (destroyed || requestSeq != activeRequestSeq) {
                            return;
                        }
                        loading = false;
                        loadError = "";
                        lastHttpStatus = 200;
                        snapshot = data;
                        autoSync.markSynced();
                        updateHeaderSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed || requestSeq != activeRequestSeq) {
                            return;
                        }
                        loading = false;
                        loadError = message != null ? message : "Unable to load admin dashboard.";
                        lastHttpStatus = httpStatus;
                        autoSync.markSynced();
                        EveErrorReporter.reportAsyncFailure("EveAdminControlCenterActivity", "loadDashboard", loadError, httpStatus);
                        if (snapshot != null) {
                            BulletinFactory.of(EveAdminControlCenterActivity.this).createErrorBulletin(loadError).show();
                        }
                        updateList();
                    }
                };
        activeCallback = callback;
        repo.loadDashboardAsync(callback);
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            boolean authBlocked = lastHttpStatus == 401 || lastHttpStatus == 403;
            if (globalSearchQuery.isEmpty() && snapshot == null && !loadError.isEmpty() && !authBlocked) {
                chrome.showErrorState("Couldn't Load Admin Dashboard", loadError, this::refreshDashboard);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        EveUserProfile cached = EveAuthManager.getInstance().getCachedProfile();
        String accountLabel = cached != null && !cached.email.isEmpty() ? cached.email : "Not signed in";
        boolean needsAuthAction = cached == null || lastHttpStatus == 401 || lastHttpStatus == 403;
        boolean hasPartialWarnings = snapshot != null && !snapshot.partialWarnings.isEmpty();

        if (needsAuthAction || !loadError.isEmpty() || hasPartialWarnings) {
            if (needsAuthAction) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_ADMIN_SIGN_IN,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.settings_account,
                        cached == null || lastHttpStatus == 401 ? "Sign In Admin Account" : "Switch Admin Account",
                        accountLabel,
                        null));
            }
            if (!loadError.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_ADMIN_REFRESH,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_retry,
                        "Retry Dashboard",
                        loadError,
                        lastHttpStatus > 0 ? "HTTP " + lastHttpStatus : "Offline"));
            } else if (hasPartialWarnings) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_ADMIN_REFRESH,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_warning,
                        "Partial Sync Warning",
                        snapshot.partialWarnings.get(0),
                        "Retry"));
            }
            items.add(UItem.asShadow(null));
        }

        EveAdminModels.AdminProfile profile = snapshot != null ? snapshot.adminProfile : null;
        boolean hasSnapshot = snapshot != null && profile != null;

        if (!hasSnapshot) {
            // Fail-closed: never expose admin modules until verified permissions (hasSnapshot) are loaded.
            if (loadError.isEmpty()) {
                for (int i = 0; i < 6; i++) {
                    items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
                }
            } else if (needsAuthAction) {
                items.add(UItem.asShadow("Sign in with an authorized admin account and tap Retry to load your verified permissions."));
            }
            return;
        }

        if (!globalSearchQuery.isEmpty()) {
            fillGlobalSearchItems(items);
            return;
        }

        boolean canAdmins = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS);
        boolean canAnalytics = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
        boolean canAnnouncements = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_SEND_BROADCASTS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
        boolean canExams = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_SYLLABUS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean canGeneratedTests = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
        boolean canQuestions = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean canBanners = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONTENT);
        boolean canModeration = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
        boolean canPremium = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
        boolean canStudents = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_USERS);
        boolean canConfig = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG);

        // Card 1: Top Compact Status Card (Owner Avatar + Name/Email + Role badge + summary)
        boolean isOwner = isOwnerProfile(profile, cached);
        String ownerDisplayName = cached != null && !TextUtils.isEmpty(cached.displayName)
                ? cached.displayName
                : (!TextUtils.isEmpty(profile.customTitle) ? profile.customTitle : "EVE Administrator");
        String ownerEmail = !TextUtils.isEmpty(profile.email) ? profile.email : accountLabel;
        String ownerPhoto = cached != null ? cached.photoUrl : "";
        String roleBadge = isOwner ? "Owner" : "Admin";
        int roleBadgeStyle = isOwner
                ? EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE
                : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
        String compactSummary = buildCompactSummary(ownerEmail, snapshot, canExams, canStudents || canAnalytics);
        items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                ID_OWNER_STATUS_CARD,
                profile,
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        !TextUtils.isEmpty(ownerEmail) ? ownerEmail : "eve_owner",
                        ownerDisplayName,
                        compactSummary,
                        ownerPhoto,
                        roleBadge,
                        roleBadgeStyle)));
        items.add(UItem.asShadow(null));

        EveAdminModels.AppConfigModel effectiveCfg = appConfig != null ? appConfig : repo.getCachedAppConfig();
        long nowMs = System.currentTimeMillis();
        boolean maintenanceActive = effectiveCfg != null && effectiveCfg.maintenanceMode
                && (effectiveCfg.maintenanceEndAt == 0L || effectiveCfg.maintenanceEndAt > nowMs);
        int minVer = effectiveCfg != null ? Math.max(1, effectiveCfg.minSupportedVersionCode) : 1;
        boolean canOpenConfig = canConfig;

        List<OverviewKpiTile> kpiTiles = buildOverviewKpiTiles(profile, snapshot, effectiveCfg, nowMs);
        Context kpiCtx = getParentActivity() != null ? getParentActivity() : (listView != null ? listView.getContext() : null);
        if (!kpiTiles.isEmpty() && kpiCtx != null) {
            items.add(UItem.asCustom(ID_LIVE_OVERVIEW_CARD, buildLiveOverviewCardView(kpiCtx, kpiTiles, profile, snapshot, maintenanceActive)));
            items.add(UItem.asShadow(null));
        }

        // Status & Config Hub Entry Row (Maintenance & Version visibility; tapping opens App Config & Maintenance Hub)
        StringBuilder statusSub = new StringBuilder();
        if (maintenanceActive && effectiveCfg.maintenanceEndAt > nowMs) {
            statusSub.append("Ends ").append(EveAdminUiChrome.formatDateTime(effectiveCfg.maintenanceEndAt));
        } else {
            statusSub.append(maintenanceActive ? "Active" : "Online").append(" \u2022 Min v").append(minVer);
        }
        if (canModeration && snapshot.pendingReports > 0) {
            statusSub.append(" \u2022 ").append(snapshot.pendingReports).append(" Flags");
        }
        if (canPremium && snapshot.pendingTransactions > 0) {
            statusSub.append(" \u2022 ").append(snapshot.pendingTransactions).append(" Orders");
        }
        IconBackgroundColors statusBg = maintenanceActive ? IconBackgroundColors.RED : IconBackgroundColors.GREEN;
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_STATUS_CHIP_ROW,
                statusBg.top, statusBg.bottom,
                R.drawable.msg_settings,
                "Maintenance",
                statusSub.toString(),
                canOpenConfig ? (maintenanceActive ? "Active" : "Online") : (maintenanceActive ? "Maint" : "Live")));
        items.add(UItem.asShadow(null));

        // Card 1: Content & Exams (consolidated master Exams + conditional Pending Review)
        if (canExams || canGeneratedTests || canQuestions || canBanners || canAnnouncements || canConfig) {
            items.add(UItem.asHeader("Content & Exams"));
            if (canExams) {
                int activeExamsCount = resolveActiveExamsCount(snapshot);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_EXAMS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_folders,
                        "Exams",
                        activeExamsCount + " active \u2022 " + snapshot.totalTests + " tests \u2022 Topics & Autopilot",
                        String.valueOf(snapshot.totalExams)));
            }
            if (canGeneratedTests) {
                int pendingReviewCount = 0;
                if (!snapshot.generatedTests.isEmpty()) {
                    for (EveAdminModels.AdminGeneratedTestItem t : snapshot.generatedTests) {
                        if (t != null && EveAdminGeneratedTestsReviewFragment.classifyReviewTab(t)
                                == EveAdminGeneratedTestsReviewFragment.TAB_PENDING) {
                            pendingReviewCount++;
                        }
                    }
                } else {
                    pendingReviewCount = Math.max(0, snapshot.draftTests);
                }
                if (pendingReviewCount > 0) {
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            ID_MOD_TEST_REVIEW_QUEUE,
                            IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                            R.drawable.msg_recent,
                            "Pending Review",
                            pendingReviewCount + (pendingReviewCount == 1
                                    ? " test awaiting approval"
                                    : " tests awaiting approval"),
                            String.valueOf(pendingReviewCount)));
                }
            }
            if (canBanners) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_BANNERS,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_photos,
                        "Home Banners",
                        "Home carousel media & links",
                        null));
            }
            if (canAnnouncements) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_ANNOUNCEMENTS_QUIZZES,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_channel,
                        "Announcements & Quizzes",
                        "Channel DP, name & scheduled posts",
                        null));
            }
            if (canConfig) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_LEADERBOARD_APPEARANCE,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_palette,
                        "Leaderboard Appearance",
                        "Global hero & podium icons",
                        null));
            }
            items.add(UItem.asShadow(null));
        }

        // Card 2: People & Revenue (3 clean rows)
        if (canStudents || canAdmins || canPremium) {
            items.add(UItem.asHeader("People & Revenue"));
            if (canStudents) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_STUDENTS,
                        IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                        R.drawable.settings_account,
                        "Students",
                        hasSnapshot
                                ? (snapshot.activeStudents + " online \u2022 Student directory")
                                : "Directory, filters & performance",
                        hasSnapshot ? String.valueOf(snapshot.totalStudents) : null));
            }
            if (canAdmins) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_ADMINS,
                        IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                        R.drawable.settings_privacy,
                        "Admin Roles",
                        "Team rights & permissions",
                        null));
            }
            if (canPremium) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_PREMIUM_HUB,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.settings_premium,
                        "Premium",
                        hasSnapshot
                                ? ("\u20B9" + snapshot.totalRevenueInr + " \u2022 " + snapshot.activePremiumUsers + " active \u2022 " + snapshot.pendingTransactions + " pending")
                                : "Plans, UPI QR & orders",
                        hasSnapshot && snapshot.pendingTransactions > 0 ? String.valueOf(snapshot.pendingTransactions) : null));
            }
            items.add(UItem.asShadow(null));
        }

        // Card 3: Quality & System (3 clean rows)
        if (canModeration || canAnalytics) {
            items.add(UItem.asHeader("Quality & System"));
            if (canModeration) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_MODERATION_INBOX,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_discuss,
                        "Reported Questions",
                        "Flagged questions & student feedback",
                        hasSnapshot && snapshot.pendingReports > 0 ? String.valueOf(snapshot.pendingReports) : null));
            }
            if (canAnalytics) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_INSIGHTS_SYSTEM,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_stats,
                        "Analytics & Health",
                        hasSnapshot
                                ? (snapshot.completedAttempts + " attempts \u2022 Avg " + String.format(Locale.US, "%.1f", snapshot.averageScorePct))
                                : "Weak topics, crashes & API health",
                        hasSnapshot ? String.valueOf(snapshot.completedAttempts) : null));
            }
            if (canAnalytics) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_AUDIT,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_log,
                        "Audit Log",
                        "Categorized admin action history",
                        null));
            }
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || !EveAdminConfig.isAdminAvailable()) {
            return;
        }
        EveAdminModels.AdminProfile profile = snapshot != null ? snapshot.adminProfile : null;
        switch (item.id) {
            case ID_ADMIN_REFRESH:
                refreshDashboard();
                break;
            case ID_OWNER_STATUS_CARD:
                openAdminAccountActionsSheet();
                break;
            case ID_ADMIN_SIGN_IN:
                startAdminSignIn();
                break;
            case ID_STATUS_CHIP_ROW:
                if (snapshot != null && snapshot.adminProfile != null
                        && EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG)) {
                    openMaintenanceEditor();
                }
                break;
            case ID_MOD_EXAMS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamsFragment());
                break;
            case ID_MOD_TEST_REVIEW_QUEUE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
                break;
            case ID_MOD_BANNERS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminBannersFragment());
                break;
            case ID_MOD_ANNOUNCEMENTS_QUIZZES:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminBroadcastsFragment());
                break;
            case ID_MOD_LEADERBOARD_APPEARANCE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminLeaderboardThemeFragment());
                break;
            case ID_MOD_STUDENTS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminStudentsFragment());
                break;
            case ID_MOD_ADMINS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminRolesFragment());
                break;
            case ID_MOD_PREMIUM_HUB:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminPremiumHubFragment());
                break;
            case ID_MOD_MODERATION_INBOX:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminModerationInboxFragment());
                break;
            case ID_MOD_REPORTS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFlaggedReportsFragment());
                break;
            case ID_MOD_FEEDBACK:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminFeedbackFragment());
                break;
            case ID_MOD_INCIDENTS_BOARD:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminIncidentsBoardFragment(profile));
                break;
            case ID_MOD_CRASHES:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminCrashReportsFragment(profile));
                break;
            case ID_MOD_INSIGHTS_SYSTEM:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminInsightsAndSystemFragment(profile));
                break;
            case ID_MOD_API_USAGE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminApiUsageFragment());
                break;
            case ID_MOD_APP_CONFIG:
                openMaintenanceEditor();
                break;
            case ID_MOD_AUDIT:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminAuditLogFragment());
                break;
            default:
                handleGlobalSearchClick(item.id);
                break;
        }
    }

    private void onGlobalSearchQueryChanged(String query) {
        globalSearchQuery = query != null ? query.trim() : "";
        AndroidUtilities.cancelRunOnUIThread(debouncedSearchRunnable);
        if (globalSearchQuery.isEmpty()) {
            globalSearchLoading = false;
            globalSearchError = "";
            globalSearchResult = null;
            globalSearchSeq++;
            updateList();
            return;
        }
        globalSearchLoading = true;
        globalSearchError = "";
        globalSearchResult = null;
        updateList();
        AndroidUtilities.runOnUIThread(debouncedSearchRunnable, 260L);
    }

    private void executeGlobalSearch() {
        if (destroyed || globalSearchQuery.isEmpty()) {
            return;
        }
        final int seq = ++globalSearchSeq;
        final String querySnapshot = globalSearchQuery;
        EveAdminRepository.ResultCallback<EveAdminModels.GlobalSearchResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.GlobalSearchResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.GlobalSearchResult data) {
                        if (destroyed || seq != globalSearchSeq) return;
                        globalSearchLoading = false;
                        globalSearchError = "";
                        globalSearchResult = data;
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed || seq != globalSearchSeq) return;
                        globalSearchLoading = false;
                        globalSearchError = !TextUtils.isEmpty(message) ? message : "Remote search unavailable.";
                        EveErrorReporter.reportAsyncFailure("EveAdminControlCenterActivity", "globalSearch", message, httpStatus);
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.globalAdminSearch(token, querySnapshot)));
    }

    private void fillGlobalSearchItems(ArrayList<UItem> items) {
        String q = globalSearchQuery.toLowerCase(Locale.US);
        boolean anyResult = false;

        // Matching Admin Modules
        List<UItem> moduleMatches = new ArrayList<>();
        EveAdminModels.AdminProfile profile = snapshot != null ? snapshot.adminProfile : null;
        boolean hasSnapshot = snapshot != null;
        Object[][] quickModules = new Object[][] {
                { ID_MOD_EXAMS, "Exams", "Content & Exams" },
                { ID_MOD_TEST_REVIEW_QUEUE, "Pending Review", "Content & Exams" },
                { ID_MOD_BANNERS, "Home Banners", "Content & Exams" },
                { ID_MOD_ANNOUNCEMENTS_QUIZZES, "Announcements & Quizzes", "Content & Exams" },
                { ID_MOD_LEADERBOARD_APPEARANCE, "Leaderboard Appearance", "Content & Exams" },
                { ID_MOD_STUDENTS, "Students", "People & Revenue" },
                { ID_MOD_ADMINS, "Admin Roles", "People & Revenue" },
                { ID_MOD_PREMIUM_HUB, "Premium", "People & Revenue" },
                { ID_MOD_MODERATION_INBOX, "Reported Questions", "Quality & System" },
                { ID_MOD_REPORTS, "Flagged Questions & Reports", "Quality & System" },
                { ID_MOD_FEEDBACK, "Student Feedback", "Quality & System" },
                { ID_MOD_INSIGHTS_SYSTEM, "Analytics & Health", "Quality & System" },
                { ID_MOD_INCIDENTS_BOARD, "Health & Incidents Board", "Quality & System" },
                { ID_MOD_CRASHES, "Crash Reports", "Quality & System" },
                { ID_MOD_API_USAGE, "API Usage", "Quality & System" },
                { ID_STATUS_CHIP_ROW, "Maintenance & Config", "Quality & System" },
                { ID_MOD_AUDIT, "Audit Log", "Quality & System" },
        };
        for (Object[] mod : quickModules) {
            int modId = (Integer) mod[0];
            if (hasSnapshot && !hasModuleSearchAccess(modId, profile)) {
                continue;
            }
            String title = (String) mod[1];
            String cat = (String) mod[2];
            if (title.toLowerCase(Locale.US).contains(q) || cat.toLowerCase(Locale.US).contains(q)) {
                moduleMatches.add(SettingsActivity.SettingCell.Factory.of(
                        modId,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_search, title, cat, "Open"));
            }
        }
        if (!moduleMatches.isEmpty()) {
            anyResult = true;
            items.add(UItem.asHeader("Admin Modules"));
            items.addAll(moduleMatches);
            items.add(UItem.asShadow(null));
        }

        if (globalSearchLoading && globalSearchResult == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }

        if (globalSearchResult != null) {
            if (!globalSearchResult.students.isEmpty()) {
                anyResult = true;
                items.add(UItem.asHeader("Students (" + globalSearchResult.students.size() + ")"));
                for (int i = 0; i < globalSearchResult.students.size(); i++) {
                    EveAdminModels.AdminStudentItem s = globalSearchResult.students.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SEARCH_STUDENT_ID + i,
                            IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                            R.drawable.settings_account,
                            s.displayName,
                            (!TextUtils.isEmpty(s.email) ? s.email : s.category),
                            s.disabled ? "Suspended" : "Active"));
                }
                items.add(UItem.asShadow(null));
            }
            if (!globalSearchResult.exams.isEmpty()) {
                anyResult = true;
                items.add(UItem.asHeader("Exams (" + globalSearchResult.exams.size() + ")"));
                for (int i = 0; i < globalSearchResult.exams.size(); i++) {
                    EveAdminModels.AdminExamItem ex = globalSearchResult.exams.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SEARCH_EXAM_ID + i,
                            IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                            R.drawable.msg_folders,
                            EveAnimatedEmojiHelper.decode(ex.examName, null),
                            ex.category + " • " + ex.questionCount + " Qs",
                            ex.publishMode));
                }
                items.add(UItem.asShadow(null));
            }
            if (!globalSearchResult.generatedTests.isEmpty()) {
                anyResult = true;
                items.add(UItem.asHeader("Mock Tests (" + globalSearchResult.generatedTests.size() + ")"));
                for (int i = 0; i < globalSearchResult.generatedTests.size(); i++) {
                    EveAdminModels.AdminGeneratedTestItem t = globalSearchResult.generatedTests.get(i);
                    android.text.SpannableStringBuilder sub = new android.text.SpannableStringBuilder(
                            EveAnimatedEmojiHelper.decode(t.examName, null));
                    sub.append(" • ").append(String.valueOf(t.questionCount)).append(" Qs");
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SEARCH_TEST_ID + i,
                            IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                            R.drawable.msg_list,
                            EveAnimatedEmojiHelper.decode(t.title, null),
                            sub,
                            t.status));
                }
                items.add(UItem.asShadow(null));
            }
            if (!globalSearchResult.questions.isEmpty()) {
                anyResult = true;
                items.add(UItem.asHeader("Questions (" + globalSearchResult.questions.size() + ")"));
                for (int i = 0; i < globalSearchResult.questions.size(); i++) {
                    EveAdminModels.AdminQuestionItem qq = globalSearchResult.questions.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SEARCH_QUESTION_ID + i,
                            IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                            R.drawable.msg_info,
                            qq.questionText,
                            !TextUtils.isEmpty(qq.topic) ? qq.topic : "Question Bank",
                            null));
                }
                items.add(UItem.asShadow(null));
            }
            if (!globalSearchResult.broadcasts.isEmpty()) {
                anyResult = true;
                items.add(UItem.asHeader("Broadcasts (" + globalSearchResult.broadcasts.size() + ")"));
                for (int i = 0; i < globalSearchResult.broadcasts.size(); i++) {
                    EveAdminModels.BroadcastItem b = globalSearchResult.broadcasts.get(i);
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SEARCH_BROADCAST_ID + i,
                            IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                            R.drawable.msg_send,
                            !TextUtils.isEmpty(b.title) ? b.title : "Announcement",
                            b.message,
                            b.status));
                }
                items.add(UItem.asShadow(null));
            }
        }
        if (!anyResult && !globalSearchLoading) {
            items.add(UItem.asShadow(!globalSearchError.isEmpty()
                    ? ("Search error: " + globalSearchError)
                    : ("No matching admin modules, students, exams, tests, or questions for \"" + globalSearchQuery + "\".")));
        }
    }

    private static boolean hasModuleSearchAccess(int modId, @Nullable EveAdminModels.AdminProfile profile) {
        switch (modId) {
            case ID_MOD_EXAMS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_SYLLABUS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
            case ID_MOD_TEST_REVIEW_QUEUE:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
            case ID_MOD_BANNERS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONTENT);
            case ID_MOD_ANNOUNCEMENTS_QUIZZES:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_SEND_BROADCASTS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
            case ID_MOD_LEADERBOARD_APPEARANCE:
            case ID_MOD_APP_CONFIG:
            case ID_STATUS_CHIP_ROW:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG);
            case ID_MOD_STUDENTS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_USERS);
            case ID_MOD_ADMINS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS);
            case ID_MOD_PREMIUM_HUB:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
            case ID_MOD_MODERATION_INBOX:
            case ID_MOD_REPORTS:
            case ID_MOD_FEEDBACK:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
            case ID_MOD_CRASHES:
            case ID_MOD_INSIGHTS_SYSTEM:
            case ID_MOD_INCIDENTS_BOARD:
            case ID_MOD_API_USAGE:
            case ID_MOD_AUDIT:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
            default:
                return false;
        }
    }

    public static int resolveActiveExamsCount(@Nullable EveAdminModels.DashboardSnapshot snapshot) {
        return snapshot != null ? Math.max(0, snapshot.publishedExams) : 0;
    }

    public static String buildCompactSummary(
            @NonNull String ownerEmail,
            @Nullable EveAdminModels.DashboardSnapshot snapshot,
            boolean canExams,
            boolean canStudentsOrAnalytics) {
        StringBuilder sb = new StringBuilder(ownerEmail);
        if (snapshot != null) {
            if (canExams) {
                sb.append(" \u2022 ").append(snapshot.totalExams).append(" Exams");
            }
            if (canStudentsOrAnalytics) {
                sb.append(" \u2022 ").append(snapshot.totalStudents).append(" Students");
            }
        }
        return sb.toString();
    }

    public static final class OverviewKpiTile {
        public final String key;
        public final String label;
        public final String value;
        public final String subtitle;

        public OverviewKpiTile(String key, String label, String value, String subtitle) {
            this.key = key;
            this.label = label;
            this.value = value;
            this.subtitle = subtitle;
        }
    }

    @NonNull
    public static List<OverviewKpiTile> buildOverviewKpiTiles(
            @Nullable EveAdminModels.AdminProfile profile,
            @Nullable EveAdminModels.DashboardSnapshot snapshot,
            @Nullable EveAdminModels.AppConfigModel cfg,
            long nowMs) {
        List<OverviewKpiTile> tiles = new ArrayList<>();
        if (profile == null || snapshot == null) {
            return tiles;
        }
        boolean canExams = EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean canStudents = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_USERS);
        boolean canAnalytics = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
        boolean canModeration = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
        boolean canPremium = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
        boolean canConfig = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG);

        if (canExams) {
            int liveCount = resolveActiveExamsCount(snapshot);
            int reviewCount = Math.max(0, snapshot.draftTests);
            tiles.add(new OverviewKpiTile(
                    "exams",
                    "Active Exams",
                    liveCount + " live",
                    reviewCount + " pending review"
            ));
        }
        if (canStudents || canAnalytics) {
            tiles.add(new OverviewKpiTile(
                    "students",
                    "Students",
                    String.valueOf(snapshot.totalStudents),
                    snapshot.activeStudents + " online now"
            ));
        }
        if (canModeration || canPremium) {
            int flags = canModeration ? Math.max(0, snapshot.pendingReports) : 0;
            int orders = canPremium ? Math.max(0, snapshot.pendingTransactions) : 0;
            String sub;
            if (canModeration && canPremium) {
                sub = flags + " flags \u2022 " + orders + " orders";
            } else if (canModeration) {
                sub = flags + " flagged reports";
            } else {
                sub = orders + " pending orders";
            }
            tiles.add(new OverviewKpiTile(
                    "pending",
                    "Pending Actions",
                    String.valueOf(flags + orders),
                    sub
            ));
        }
        if (canConfig || canAnalytics) {
            boolean maintOn = cfg != null && cfg.maintenanceMode
                    && (cfg.maintenanceEndAt == 0L || cfg.maintenanceEndAt > nowMs);
            int minVer = cfg != null ? Math.max(1, cfg.minSupportedVersionCode) : 1;
            tiles.add(new OverviewKpiTile(
                    "system",
                    "System Status",
                    maintOn ? "Maintenance ON" : "Healthy",
                    "Min v" + minVer
            ));
        }
        return tiles;
    }

    private View buildLiveOverviewCardView(
            @NonNull Context context,
            @NonNull List<OverviewKpiTile> tiles,
            @NonNull EveAdminModels.AdminProfile profile,
            @NonNull EveAdminModels.DashboardSnapshot snap,
            boolean maintenanceActive) {
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout wrapper = new LinearLayout(context);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
        wrapper.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView headerTv = new TextView(context);
        headerTv.setText("Live Overview");
        headerTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        headerTv.setTypeface(AndroidUtilities.bold());
        headerTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        headerTv.setPadding(dp(4), 0, dp(4), dp(8));
        wrapper.addView(headerTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        int tileBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int tilePressed = Theme.getColor(Theme.key_listSelector, rp);
        int titleColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int valueColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int subColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int alertColor = Theme.getColor(Theme.key_text_RedBold, rp);
        int okColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);

        for (int i = 0; i < tiles.size(); i += 2) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 2; col++) {
                int idx = i + col;
                if (idx >= tiles.size()) {
                    View spacer = new View(context);
                    row.addView(spacer, LayoutHelper.createLinear(0, 1, 1f, col == 1 ? 8 : 0, 0, 0, 0));
                    continue;
                }
                OverviewKpiTile t = tiles.get(idx);
                LinearLayout tileView = new LinearLayout(context);
                tileView.setOrientation(LinearLayout.VERTICAL);
                tileView.setPadding(dp(12), dp(10), dp(12), dp(10));
                tileView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(12), tileBg, tilePressed));

                TextView labelTv = new TextView(context);
                labelTv.setText(t.label);
                labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                labelTv.setTextColor(titleColor);
                labelTv.setMaxLines(1);
                labelTv.setEllipsize(TextUtils.TruncateAt.END);
                tileView.addView(labelTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                TextView valueTv = new TextView(context);
                valueTv.setText(t.value);
                valueTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
                valueTv.setTypeface(AndroidUtilities.bold());
                boolean highlightWarn = ("system".equals(t.key) && maintenanceActive)
                        || ("pending".equals(t.key) && !("0".equals(t.value)));
                valueTv.setTextColor("system".equals(t.key) && !maintenanceActive ? okColor : (highlightWarn ? alertColor : valueColor));
                valueTv.setMaxLines(1);
                valueTv.setEllipsize(TextUtils.TruncateAt.END);
                valueTv.setPadding(0, dp(2), 0, dp(2));
                tileView.addView(valueTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                TextView subTv = new TextView(context);
                subTv.setText(t.subtitle);
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                subTv.setTextColor(subColor);
                subTv.setMaxLines(1);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                tileView.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                tileView.setOnClickListener(v -> handleKpiTileClick(t.key, profile, snap, maintenanceActive));
                row.addView(tileView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, col == 1 ? 8 : 0, 0, 0, 0));
            }
            wrapper.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, (i + 2 < tiles.size()) ? 8 : 0));
        }
        return wrapper;
    }

    private void handleKpiTileClick(
            @NonNull String key,
            @NonNull EveAdminModels.AdminProfile profile,
            @NonNull EveAdminModels.DashboardSnapshot snap,
            boolean maintenanceActive) {
        if (!EveAdminConfig.isAdminAvailable()) return;
        if ("exams".equals(key)) {
            boolean onlyGenTests = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)
                    && !EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS)
                    && !EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_SYLLABUS)
                    && !EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
            if (onlyGenTests && snap.draftTests > 0) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
            } else {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamsFragment());
            }
        } else if ("students".equals(key)) {
            if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_USERS)) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminStudentsFragment());
            } else {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminInsightsAndSystemFragment(profile));
            }
        } else if ("pending".equals(key)) {
            boolean canMod = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
            boolean canPrem = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
            if (canMod && (!canPrem || snap.pendingReports >= snap.pendingTransactions)) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminModerationInboxFragment());
            } else if (canPrem) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminPaymentsFragment());
            }
        } else if ("system".equals(key)) {
            boolean canCfg = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG);
            boolean canAna = EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
            if (canCfg && (maintenanceActive || !canAna)) {
                openMaintenanceEditor();
            } else if (canAna) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminSystemHealthFragment(null));
            }
        }
    }

    private void handleGlobalSearchClick(int id) {
        if (globalSearchResult == null) return;
        if (id >= BASE_SEARCH_STUDENT_ID && id < BASE_SEARCH_EXAM_ID) {
            int idx = id - BASE_SEARCH_STUDENT_ID;
            if (idx >= 0 && idx < globalSearchResult.students.size()) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminStudentDetailFragment(globalSearchResult.students.get(idx), this::refreshDashboard));
            }
        } else if (id >= BASE_SEARCH_EXAM_ID && id < BASE_SEARCH_TEST_ID) {
            int idx = id - BASE_SEARCH_EXAM_ID;
            if (idx >= 0 && idx < globalSearchResult.exams.size()) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(
                        globalSearchResult.exams.get(idx),
                        snapshot != null ? snapshot.generatedTests : null,
                        this::refreshDashboard));
            }
        } else if (id >= BASE_SEARCH_TEST_ID && id < BASE_SEARCH_QUESTION_ID) {
            int idx = id - BASE_SEARCH_TEST_ID;
            if (idx >= 0 && idx < globalSearchResult.generatedTests.size()) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
            }
        } else if (id >= BASE_SEARCH_QUESTION_ID && id < BASE_SEARCH_BROADCAST_ID) {
            int idx = id - BASE_SEARCH_QUESTION_ID;
            if (idx >= 0 && idx < globalSearchResult.questions.size()) {
                EveAdminModels.AdminQuestionItem qItem = globalSearchResult.questions.get(idx);
                EveAdminModels.AdminExamItem targetExam = findExamById(qItem.examId);
                if (targetExam != null) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionsFragment(targetExam));
                } else {
                    openQuestionsPicker();
                }
            }
        } else if (id >= BASE_SEARCH_BROADCAST_ID) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminBroadcastsFragment());
        }
    }

    @Nullable
    private EveAdminModels.AdminExamItem findExamById(@Nullable String examId) {
        if (TextUtils.isEmpty(examId)) return null;
        if (snapshot != null && snapshot.exams != null) {
            for (EveAdminModels.AdminExamItem ex : snapshot.exams) {
                if (examId.equals(ex.id)) return ex;
            }
        }
        EveAdminRepository.ExamsCatalogData cat = repo.getCachedExamsCatalog();
        if (cat != null && cat.exams != null) {
            for (EveAdminModels.AdminExamItem ex : cat.exams) {
                if (examId.equals(ex.id)) return ex;
            }
        }
        return null;
    }

    private void openMaintenanceEditor() {
        EveAdminUiChrome.safePresentFragment(this, new EveAdminMaintenanceConfigFragment(appConfig, () -> {
            appConfig = repo.getCachedAppConfig();
            loadLiveAppConfig(true);
            refreshDashboard();
        }));
    }

    private void openQuestionsPicker() {
        openExamPicker(
                "Question Bank",
                "Pick exam",
                KEY_LAST_QUESTIONS_EXAM_ID,
                (pickerFragment, examItem, allExams) -> EveAdminUiChrome.safePresentFragment(pickerFragment,
                        new EveAdminQuestionsFragment(examItem), true));
    }

    private void openExamPicker(
            String title,
            String subtitle,
            String prefKey,
            EveAdminExamPickerFragment.PickDelegate onPicked) {
        List<EveAdminModels.AdminExamItem> examList = snapshot != null && !snapshot.exams.isEmpty()
                ? snapshot.exams
                : null;
        if (examList == null) {
            EveAdminRepository.ExamsCatalogData cat = repo.getCachedExamsCatalog();
            if (cat != null && !cat.exams.isEmpty()) {
                examList = cat.exams;
            }
        }
        EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPickerFragment(title, subtitle, prefKey, examList, onPicked));
    }

    private void openAdminAccountActionsSheet() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        EveUserProfile cached = EveAuthManager.getInstance().getCachedProfile();
        String title = cached != null && !TextUtils.isEmpty(cached.email)
                ? ("Admin Session • " + cached.email)
                : "Admin Session";
        EveAdminDialogUi.showIconActionSheet(
                this,
                title,
                new CharSequence[] {
                        "Switch Admin Gmail",
                        "Lock & Sign Out Admin",
                        LocaleController.getString(R.string.Cancel)
                },
                new int[] {
                        R.drawable.settings_account,
                        R.drawable.msg_leave,
                        R.drawable.msg_close
                },
                new boolean[] { false, true, false },
                which -> {
                    if (which == 0) {
                        startAdminSignIn();
                    } else if (which == 1) {
                        EveAuthManager.getInstance().lockAdminSessionAndRestoreStudent(activity, currentAccount, () -> {
                            BulletinFactory.of(EveAdminControlCenterActivity.this)
                                    .createSimpleBulletin(R.raw.info, "Admin session locked. Telegram session active.")
                                    .show();
                            finishFragment();
                        });
                    }
                });
    }

    private void startAdminSignIn() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        EveAuthManager.getInstance().signInWithGoogle(activity, new EveAuthManager.AuthCallback() {
            @Override
            public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                if (!EveAdminConfig.isServerAdminProfile(profile)) {
                    EveAuthManager.getInstance().lockAdminSessionAndRestoreStudent(activity, currentAccount, () -> {
                        BulletinFactory.of(EveAdminControlCenterActivity.this)
                                .createErrorBulletin(EveHiddenAdminPortalFragment.ACCESS_DENIED_MESSAGE).show();
                        finishFragment();
                    });
                    return;
                }
                EveAdminConfig.markAdminPortalUnlocked(profile);
                BulletinFactory.of(EveAdminControlCenterActivity.this)
                        .createSimpleBulletin(R.raw.info, "Signed in as " + profile.email).show();
                refreshDashboard();
            }

            @Override
            public void onError(@NonNull String message, boolean accountDisabled) {
                BulletinFactory.of(EveAdminControlCenterActivity.this)
                        .createErrorBulletin(message).show();
            }
        });
    }
}
