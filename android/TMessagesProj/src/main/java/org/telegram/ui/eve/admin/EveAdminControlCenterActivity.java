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
 * read-only Maintenance indicator chip and 5 grouped Telegram Settings cards:
 * Content, People, Revenue, Quality, and System.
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

    // 1. Content
    private static final int ID_MOD_EXAMS = 1101;
    private static final int ID_MOD_GENERATED_TESTS = 1102;
    private static final int ID_MOD_QUESTIONS = 1103;
    private static final int ID_MOD_BANNERS = 1104;
    private static final int ID_MOD_ANNOUNCEMENTS_QUIZZES = 1105;
    private static final int ID_MOD_AI_PROMPT_STUDIO = 1106;
    private static final int ID_MOD_TEST_REVIEW_QUEUE = 1107;
    private static final int ID_MOD_LEADERBOARD_APPEARANCE = 1108;
    private static final int ID_MOD_ROOMS = 1109;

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
        return Arrays.asList("Content", "People", "Revenue", "Quality", "System");
    }

    @NonNull
    public static List<String> getOrderedModuleTitles() {
        return Arrays.asList(
                "Exams",
                "Generated Tests",
                "Questions",
                "Home Banners",
                "Announcements & Quizzes",
                "AI Prompt Studio",
                "Students",
                "Admin Roles",
                "Premium & Payments",
                "Moderation & Reports",
                "Feedback",
                "Crash Reports",
                "Analytics & Health",
                "API Usage",
                "App & AI Settings",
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
    private EveAdminModels.GlobalSearchResult globalSearchResult;
    private final Runnable debouncedSearchRunnable = this::executeGlobalSearch;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::refreshDashboard);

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
        String initialSubtitle = (snapshot != null && snapshot.adminProfile != null)
                ? snapshot.adminProfile.customTitle + " • " + snapshot.adminProfile.email
                : "Admin Dashboard";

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
        refreshDashboard();
        loadLiveAppConfig();
        return chrome.rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        appConfig = repo.getCachedAppConfig();
        EveAdminModels.DashboardSnapshot latestCached = repo.getCachedSnapshot();
        if (latestCached != null && latestCached != snapshot && snapshot == null) {
            snapshot = latestCached;
            updateHeaderSubtitle();
            updateList();
        }
        loadLiveAppConfig();
        autoSync.onResume();
    }

    private void loadLiveAppConfig() {
        if (destroyed) return;
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel cfg) {
                        if (destroyed || cfg == null) return;
                        appConfig = cfg;
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(true);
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
        AndroidUtilities.cancelRunOnUIThread(debouncedSearchRunnable);
        autoSync.destroy();
        activeRequestSeq++;
        if (activeCallback != null) {
            repo.cancelDashboardCallback(activeCallback);
            activeCallback = null;
        }
        super.onFragmentDestroy();
    }

    private void updateHeaderSubtitle() {
        if (simpleActionBar != null && snapshot != null && snapshot.adminProfile != null) {
            simpleActionBar.setSubtitle(snapshot.adminProfile.customTitle + " • " + snapshot.adminProfile.email);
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
        loading = snapshot == null;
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
            listView.adapter.update(true);
        }
        if (chrome != null) {
            boolean authBlocked = lastHttpStatus == 401 || lastHttpStatus == 403;
            if (snapshot == null && !loadError.isEmpty() && !authBlocked) {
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

        if (loading && !hasSnapshot && loadError.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!globalSearchQuery.isEmpty()) {
            fillGlobalSearchItems(items);
            return;
        }

        // Card 1: Top Compact Status Card (Owner Avatar + Name/Email + Role badge + summary)
        String ownerDisplayName = cached != null && !TextUtils.isEmpty(cached.displayName)
                ? cached.displayName
                : (profile != null && !TextUtils.isEmpty(profile.customTitle) ? profile.customTitle : "EVE Administrator");
        String ownerEmail = (profile != null && !TextUtils.isEmpty(profile.email)) ? profile.email : accountLabel;
        String ownerPhoto = cached != null ? cached.photoUrl : "";
        String roleBadge = (profile != null && profile.isOwner) ? "Owner" : "Admin";
        String compactSummary = hasSnapshot
                ? (ownerEmail + " \u2022 " + snapshot.totalExams + " Exams \u2022 " + snapshot.totalStudents + " Students")
                : ownerEmail;
        items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                ID_OWNER_STATUS_CARD,
                profile,
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        !TextUtils.isEmpty(ownerEmail) ? ownerEmail : "eve_owner",
                        ownerDisplayName,
                        compactSummary,
                        ownerPhoto,
                        roleBadge,
                        EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
        items.add(UItem.asShadow(null));

        // Read-only Status Chip Row (Maintenance & Version visibility; tapping opens single editor)
        EveAdminModels.AppConfigModel effectiveCfg = appConfig != null ? appConfig : repo.getCachedAppConfig();
        boolean maintenanceActive = effectiveCfg != null && effectiveCfg.maintenanceMode;
        int minVer = effectiveCfg != null ? Math.max(1, effectiveCfg.minSupportedVersionCode) : 1;
        Activity statusAct = getParentActivity();
        Context statusCtx = statusAct != null ? statusAct : (listView != null ? listView.getContext() : null);
        if (statusCtx != null) {
            MaintenanceStatusChipView chipView = new MaintenanceStatusChipView(
                    statusCtx,
                    getResourceProvider(),
                    maintenanceActive,
                    minVer,
                    hasSnapshot ? snapshot.pendingReports : 0,
                    hasSnapshot ? snapshot.pendingTransactions : 0);
            boolean canOpenConfig = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG);
            if (canOpenConfig) {
                chipView.setOnClickListener(v -> openMaintenanceEditor());
            }
            items.add(UItem.asCustom(ID_STATUS_CHIP_ROW, chipView));
        }
        items.add(UItem.asShadow(null));

        boolean canAdmins = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS);
        boolean canAnalytics = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
        boolean canAnnouncements = !hasSnapshot
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_SEND_BROADCASTS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
        boolean canExams = !hasSnapshot
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_SYLLABUS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)
                || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean canGeneratedTests = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
        boolean canQuestions = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean canBanners = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONTENT);
        boolean canModeration = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
        boolean canPremium = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
        boolean canStudents = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_USERS);
        boolean canConfig = !hasSnapshot || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG);

        // Card 1: Content
        if (canExams || canGeneratedTests || canQuestions || canAnnouncements || canBanners) {
            items.add(UItem.asHeader("Content"));
            if (canExams) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_EXAMS,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_folders,
                        "Exams",
                        hasSnapshot
                                ? (snapshot.publishedExams + " live \u2022 " + snapshot.draftExams + " paused \u2022 Sub-Exams & Bank")
                                : "Sub-Exams, Cutoffs, Schedule & Syllabus PDF",
                        hasSnapshot ? String.valueOf(snapshot.totalExams) : null));
            }
            if (canGeneratedTests) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_GENERATED_TESTS,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_list,
                        "Generated Tests",
                        hasSnapshot
                                ? (snapshot.liveTests + " live \u2022 " + snapshot.draftTests + " draft")
                                : "Publish, preview, assemble & schedule mock tests",
                        hasSnapshot ? String.valueOf(snapshot.totalTests) : null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_TEST_REVIEW_QUEUE,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_recent,
                        "Test Review Queue",
                        "Approve, reject, regenerate & view AI errors",
                        hasSnapshot && snapshot.draftTests > 0 ? String.valueOf(snapshot.draftTests) : null));
            }
            if (canQuestions) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_QUESTIONS,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_info,
                        "Questions",
                        "Searchable exam picker, question bank & bulk CSV/JSON import",
                        null));
            }
            if (canBanners) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_BANNERS,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_photos,
                        "Home Banners",
                        "Video & image carousel links, ordering & media",
                        null));
            }
            if (canAnnouncements) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_ANNOUNCEMENTS_QUIZZES,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_send,
                        "Announcements & Quizzes",
                        "Broadcast channel, stickers, emojis & student quizzes",
                        null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_ROOMS,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_groups,
                        "Rooms & Groups",
                        "Channels, study groups, permissions, mutes & invites",
                        null));
            }
            if (canExams) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_AI_PROMPT_STUDIO,
                        IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                        R.drawable.msg_edit,
                        "AI Prompt Studio",
                        "Searchable exam picker & AI mock test prompt templates",
                        null));
            }
            if (EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONFIG)) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_LEADERBOARD_APPEARANCE,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_palette,
                        "Leaderboard Appearance",
                        "Global animated hero icon & top-3 podium badges",
                        null));
            }
            items.add(UItem.asShadow(null));
        }

        // Card 2: People
        if (canStudents || canAdmins) {
            items.add(UItem.asHeader("People"));
            if (canStudents) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_STUDENTS,
                        IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                        R.drawable.settings_account,
                        "Students",
                        hasSnapshot
                                ? (snapshot.activeStudents + " active now \u2022 Directory & performance")
                                : "Overview stats, quick filters, search & performance",
                        hasSnapshot ? String.valueOf(snapshot.totalStudents) : null));
            }
            if (canAdmins) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_ADMINS,
                        IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                        R.drawable.settings_privacy,
                        "Admin Roles",
                        "Delegate granular team rights & permissions",
                        null));
            }
            items.add(UItem.asShadow(null));
        }

        // Card 3: Revenue
        if (canPremium) {
            items.add(UItem.asHeader("Revenue"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_MOD_PREMIUM_HUB,
                    0xFFB659FF, 0xFF617CFF,
                    R.drawable.settings_premium,
                    "Premium & Payments",
                    hasSnapshot
                            ? ("\u20B9" + snapshot.totalRevenueInr + " earned \u2022 " + snapshot.activePremiumUsers + " active \u2022 " + snapshot.pendingTransactions + " pending")
                            : "Plans & UPI QR, Subscribers & Payment Orders",
                    hasSnapshot && snapshot.pendingTransactions > 0 ? String.valueOf(snapshot.pendingTransactions) : null));
            items.add(UItem.asShadow(null));
        }

        // Card 4: Quality
        if (canModeration || canAnalytics) {
            items.add(UItem.asHeader("Quality"));
            if (canModeration) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_MODERATION_INBOX,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_discuss,
                        "Moderation Inbox",
                        "Unified reports & student feedback workflow (New / Active / Resolved)",
                        null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_REPORTS,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_report,
                        "Moderation & Reports",
                        "Flagged questions fixer & pending student reports",
                        hasSnapshot && snapshot.pendingReports > 0 ? String.valueOf(snapshot.pendingReports) : null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_FEEDBACK,
                        IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                        R.drawable.settings_ask,
                        "Feedback",
                        "Student feedback messages, replies & topic posts",
                        null));
            }
            if (canAnalytics) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_CRASHES,
                        IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                        R.drawable.settings_sounds,
                        "Crash Reports",
                        "Aggregated crash signatures, top frames & incidents",
                        null));
            }
            items.add(UItem.asShadow(null));
        }

        // Card 5: System
        if (canConfig || canAnalytics) {
            items.add(UItem.asHeader("System"));
            if (canAnalytics) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_INSIGHTS_SYSTEM,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_stats,
                        "Analytics & Health",
                        hasSnapshot
                                ? (snapshot.completedAttempts + " attempts \u2022 Avg " + String.format(Locale.US, "%.1f", snapshot.averageScorePct) + " \u2022 D1/KV & Jobs")
                                : "Exam analytics, leaderboard, D1/KV health & generation jobs",
                        hasSnapshot ? String.valueOf(snapshot.completedAttempts) : null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_INCIDENTS_BOARD,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_warning,
                        "Health & Incidents Board",
                        "Open crashes, cron scheduler, API usage & AI errors",
                        null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_API_USAGE,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_recent,
                        "API Usage",
                        "Monthly AI calls, creations & cost telemetry",
                        null));
            }
            if (canConfig) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOD_APP_CONFIG,
                        IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                        R.drawable.msg_settings,
                        "App & AI Settings",
                        "Maintenance Mode editor, min version, AI provider & legal copy",
                        maintenanceActive ? "Maint ON" : "Online"));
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
            items.add(UItem.asShadow("Telegram Mini App (/admin-miniapp) stays scoped to quick Owner checks inside Telegram; full admin workflows run natively here."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (!EveAdminConfig.isAdminAvailable()) {
            return;
        }
        EveAdminModels.AdminProfile profile = snapshot != null ? snapshot.adminProfile : null;
        switch (item.id) {
            case ID_ADMIN_REFRESH:
                refreshDashboard();
                break;
            case ID_OWNER_STATUS_CARD:
            case ID_ADMIN_SIGN_IN:
                startAdminSignIn();
                break;
            case ID_STATUS_CHIP_ROW:
                openMaintenanceEditor();
                break;
            case ID_MOD_EXAMS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminExamsFragment());
                break;
            case ID_MOD_GENERATED_TESTS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment());
                break;
            case ID_MOD_TEST_REVIEW_QUEUE:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
                break;
            case ID_MOD_QUESTIONS:
                openQuestionsPicker();
                break;
            case ID_MOD_BANNERS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminBannersFragment());
                break;
            case ID_MOD_ANNOUNCEMENTS_QUIZZES:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminBroadcastsFragment());
                break;
            case ID_MOD_ROOMS:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminRoomsFragment());
                break;
            case ID_MOD_AI_PROMPT_STUDIO:
                openAiPromptStudio();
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
            globalSearchResult = null;
            globalSearchSeq++;
            updateList();
            return;
        }
        globalSearchLoading = true;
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
                        globalSearchResult = data;
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed || seq != globalSearchSeq) return;
                        globalSearchLoading = false;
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
                { ID_MOD_EXAMS, "Exams", "Content" },
                { ID_MOD_GENERATED_TESTS, "Generated Tests", "Content" },
                { ID_MOD_TEST_REVIEW_QUEUE, "Test Review Queue", "Content" },
                { ID_MOD_QUESTIONS, "Questions", "Content" },
                { ID_MOD_BANNERS, "Home Banners", "Content" },
                { ID_MOD_ANNOUNCEMENTS_QUIZZES, "Announcements & Quizzes", "Content" },
                { ID_MOD_ROOMS, "Rooms & Groups", "Content" },
                { ID_MOD_AI_PROMPT_STUDIO, "AI Prompt Studio", "Content" },
                { ID_MOD_LEADERBOARD_APPEARANCE, "Leaderboard Appearance", "Content" },
                { ID_MOD_STUDENTS, "Students", "People" },
                { ID_MOD_ADMINS, "Admin Roles", "People" },
                { ID_MOD_PREMIUM_HUB, "Premium & Payments", "Revenue" },
                { ID_MOD_MODERATION_INBOX, "Moderation Inbox", "Quality" },
                { ID_MOD_REPORTS, "Moderation & Reports", "Quality" },
                { ID_MOD_FEEDBACK, "Feedback", "Quality" },
                { ID_MOD_CRASHES, "Crash Reports", "Quality" },
                { ID_MOD_INSIGHTS_SYSTEM, "Analytics & Health", "System" },
                { ID_MOD_INCIDENTS_BOARD, "Health & Incidents Board", "System" },
                { ID_MOD_API_USAGE, "API Usage", "System" },
                { ID_MOD_APP_CONFIG, "App & AI Settings", "System" },
                { ID_MOD_AUDIT, "Audit Log", "System" },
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
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_SEARCH_TEST_ID + i,
                            IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                            R.drawable.msg_list,
                            EveAnimatedEmojiHelper.decode(t.title, null),
                            EveAnimatedEmojiHelper.stripMarkupToPlainText(t.examName) + " • " + t.questionCount + " Qs",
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
            items.add(UItem.asShadow("No matching admin modules, students, exams, tests, or questions for \"" + globalSearchQuery + "\"."));
        }
    }

    private static boolean hasModuleSearchAccess(int modId, @Nullable EveAdminModels.AdminProfile profile) {
        switch (modId) {
            case ID_MOD_EXAMS:
            case ID_MOD_AI_PROMPT_STUDIO:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_EXAMS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_SYLLABUS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
            case ID_MOD_GENERATED_TESTS:
            case ID_MOD_TEST_REVIEW_QUEUE:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
            case ID_MOD_QUESTIONS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_QUESTIONS);
            case ID_MOD_BANNERS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MANAGE_CONTENT);
            case ID_MOD_ANNOUNCEMENTS_QUIZZES:
            case ID_MOD_ROOMS:
                return EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_SEND_BROADCASTS)
                        || EveAdminConfig.hasRight(profile, EveAdminModels.RIGHT_MODERATE_FEEDBACK);
            case ID_MOD_LEADERBOARD_APPEARANCE:
            case ID_MOD_APP_CONFIG:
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
                return true;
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
            loadLiveAppConfig();
            refreshDashboard();
        }));
    }

    private void openAiPromptStudio() {
        openExamPicker(
                "AI Prompt Studio",
                "Pick exam",
                KEY_LAST_PROMPT_EXAM_ID,
                (pickerFragment, examItem, allExams) -> pickerFragment.presentFragment(
                        new EveAdminExamPromptFragment(examItem, allExams, this::refreshDashboard), true));
    }

    private void openQuestionsPicker() {
        openExamPicker(
                "Question Bank",
                "Pick exam",
                KEY_LAST_QUESTIONS_EXAM_ID,
                (pickerFragment, examItem, allExams) -> pickerFragment.presentFragment(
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

    private static final class MaintenanceStatusChipView extends LinearLayout {
        MaintenanceStatusChipView(
                Context context,
                @Nullable Theme.ResourcesProvider rp,
                boolean maintenanceActive,
                int minVersionCode,
                int pendingReports,
                int pendingOrders) {
            super(context);
            setOrientation(HORIZONTAL);
            setPadding(dp(16), dp(6), dp(16), dp(6));

            addChip(context, rp,
                    maintenanceActive ? "Maintenance Mode ON" : "System Online",
                    maintenanceActive ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteGreenText);
            addChip(context, rp, "Min v" + minVersionCode, Theme.key_windowBackgroundWhiteBlueText);
            if (pendingReports > 0) {
                addChip(context, rp, pendingReports + " Flags", Theme.key_text_RedRegular);
            }
            if (pendingOrders > 0) {
                addChip(context, rp, pendingOrders + " Orders", Theme.key_windowBackgroundWhiteBlueText);
            }
        }

        private void addChip(Context context, @Nullable Theme.ResourcesProvider rp, String text, int colorKey) {
            int fg = Theme.getColor(colorKey, rp);
            TextView chip = new TextView(context);
            chip.setText(text);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setTextColor(fg);
            chip.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(fg, 0.13f)));
            chip.setPadding(dp(10), dp(5), dp(10), dp(5));
            addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        }
    }

    private void startAdminSignIn() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        EveAuthManager.getInstance().signInWithGoogle(activity, new EveAuthManager.AuthCallback() {
            @Override
            public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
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
