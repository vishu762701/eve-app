package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen Service & Infrastructure Health monitor for EVE Admin Control Center.
 */
public class EveAdminSystemHealthFragment extends BaseFragment {

    public static final int TIMELINE_ALL = 0;
    public static final int TIMELINE_CRASH = 1;
    public static final int TIMELINE_GEN_FAILURE = 2;
    public static final int TIMELINE_ADMIN_ACTION = 3;

    private static final int MENU_SEARCH = 1;
    private static final int ID_RETRY = 101;
    private static final int ID_AI_PROBE = 201;
    private static final int ID_DEPLOYMENT_VERSION = 301;
    private static final int ID_DEPLOYMENT_MIGRATION = 302;
    private static final int ID_DEPLOYMENT_AI = 303;
    private static final int BASE_SERVICE_ID = 1000;
    private static final int BASE_TIMELINE_ID = 2000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private List<EveAdminModels.SystemServiceStatus> serviceStatuses;
    @Nullable private EveAdminModels.DeploymentStatus deploymentStatus;
    private List<EveAdminModels.OperationTimelineEntry> timelineEntries = Collections.emptyList();
    private int timelineFilterIndex = TIMELINE_ALL;
    private String searchQuery = "";
    private boolean loading;
    private boolean probingAi;
    private boolean forbidden;
    private boolean destroyed;
    private String errorText = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminSystemHealthFragment(@Nullable List<EveAdminModels.SystemServiceStatus> initialStatuses) {
        this.serviceStatuses = initialStatuses != null ? new ArrayList<>(initialStatuses) : new ArrayList<>();
        this.loading = this.serviceStatuses.isEmpty();
    }

    public static boolean canRunAiHealthProbe(@Nullable EveAdminModels.AdminProfile profile) {
        return EveAdminUiChrome.hasAnyRight(profile,
                EveAdminModels.RIGHT_MANAGE_CONFIG,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

    private boolean canProbeAi() {
        return EveAdminUiChrome.hasAnyCachedAdminRight(
                EveAdminModels.RIGHT_MANAGE_CONFIG,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS);
    }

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
    public boolean onBackPressed(boolean invoked) {
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) simpleActionBar.closeSearchField();
            return false;
        }
        return super.onBackPressed(invoked);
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
                "Service & Infrastructure Health",
                buildSummarySubtitle(serviceStatuses),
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
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search service or status", getResourceProvider(), q -> {
                searchQuery = q;
                updateList();
            });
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
        autoSync.onResume();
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

    public static String buildSummarySubtitle(@Nullable List<EveAdminModels.SystemServiceStatus> list) {
        if (list == null || list.isEmpty()) {
            return "Inspect backend, database, Firebase & media";
        }
        int verified = 0;
        int configured = 0;
        int unavailable = 0;
        for (EveAdminModels.SystemServiceStatus s : list) {
            String st = s.status != null ? s.status.toLowerCase(Locale.US) : "";
            if (st.contains("verified") || st.contains("ok") || st.contains("healthy") || st.contains("online") || st.contains("up")) {
                verified++;
            } else if (st.contains("configured") && !st.contains("unconfigured")) {
                configured++;
            } else {
                unavailable++;
            }
        }
        return verified + " verified • " + configured + " configured • " + unavailable + " unavailable";
    }

    private static final class HealthOverviewPayload {
        final EveAdminModels.SystemHealthBundle health;
        final List<EveAdminModels.OperationTimelineEntry> timeline;

        HealthOverviewPayload(EveAdminModels.SystemHealthBundle health, List<EveAdminModels.OperationTimelineEntry> timeline) {
            this.health = health;
            this.timeline = timeline != null ? timeline : Collections.emptyList();
        }
    }

    @NonNull
    public static List<EveAdminModels.OperationTimelineEntry> filterTimelineEntries(
            @Nullable List<EveAdminModels.OperationTimelineEntry> entries,
            int filterIndex) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        String targetCat = null;
        if (filterIndex == TIMELINE_CRASH) {
            targetCat = "crash";
        } else if (filterIndex == TIMELINE_GEN_FAILURE) {
            targetCat = "generation_failure";
        } else if (filterIndex == TIMELINE_ADMIN_ACTION) {
            targetCat = "admin_action";
        }
        List<EveAdminModels.OperationTimelineEntry> out = new ArrayList<>();
        for (EveAdminModels.OperationTimelineEntry e : entries) {
            if (e == null) continue;
            if (targetCat == null || targetCat.equalsIgnoreCase(e.category)) {
                out.add(e);
            }
        }
        return out;
    }

    private void reload() {
        if (destroyed) return;
        loading = serviceStatuses.isEmpty();
        forbidden = false;
        errorText = "";
        if (loading) {
            updateList();
        }
        EveAdminRepository.ResultCallback<HealthOverviewPayload> cb =
                new EveAdminRepository.ResultCallback<HealthOverviewPayload>() {
                    @Override
                    public void onSuccess(HealthOverviewPayload payload) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = false;
                        errorText = "";
                        autoSync.markSynced();
                        if (payload != null && payload.health != null) {
                            serviceStatuses = payload.health.services != null
                                    ? payload.health.services : Collections.emptyList();
                            deploymentStatus = payload.health.deployment;
                        }
                        if (payload != null && payload.timeline != null) {
                            timelineEntries = payload.timeline;
                        }
                        if (simpleActionBar != null) {
                            simpleActionBar.setSubtitle(buildSummarySubtitle(serviceStatuses));
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load service health.";
                        EveErrorReporter.reportAsyncFailure("EveAdminSystemHealthFragment", "loadSystemHealth", errorText, httpStatus);
                        if (!serviceStatuses.isEmpty()) {
                            BulletinFactory.of(EveAdminSystemHealthFragment.this).createErrorBulletin(errorText).show();
                        }
                        if (simpleActionBar != null && serviceStatuses.isEmpty() && forbidden) {
                            simpleActionBar.setSubtitle("Permission required");
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.SystemHealthBundle bundle = repo.fetchSystemHealthBundle(token);
            List<EveAdminModels.OperationTimelineEntry> timeline = Collections.emptyList();
            try {
                timeline = repo.fetchOperationsTimeline(token, 50, "all");
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminSystemHealthFragment", "fetchOperationsTimeline partial failure", t);
            }
            repo.postSuccess(cb, new HealthOverviewPayload(bundle, timeline));
        });
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && serviceStatuses.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState(
                        forbidden ? "Permission Required" : "Couldn't Load Service Health",
                        forbidden ? "Your admin role does not include permission to inspect service health." : errorText,
                        this::reload);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    forbidden ? "Permission Required" : "Retry Health Check",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && serviceStatuses.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (deploymentStatus != null) {
            items.add(UItem.asHeader("Live Deployment Status"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_DEPLOYMENT_VERSION,
                    IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.msg_info,
                    "Worker Deployment",
                    deploymentStatus.checkedAt > 0
                            ? ("Checked " + EveAdminUiChrome.formatDateTime(deploymentStatus.checkedAt))
                            : "Cloudflare Worker runtime",
                    deploymentStatus.workerVersion));
            String migTitle = !TextUtils.isEmpty(deploymentStatus.latestMigration)
                    ? deploymentStatus.latestMigration : "No migrations recorded";
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_DEPLOYMENT_MIGRATION,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_list,
                    "D1 Schema Migration",
                    migTitle,
                    deploymentStatus.appliedMigrationsCount + " applied"));
            String modelLabel = !TextUtils.isEmpty(deploymentStatus.activeAiModel)
                    ? deploymentStatus.activeAiModel : "gemini-3.8-flash";
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_DEPLOYMENT_AI,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_bot,
                    "Active AI Engine",
                    "Thinking level: " + EveAdminUiChrome.formatActionTitle(deploymentStatus.activeAiThinkingLevel),
                    modelLabel));
            items.add(UItem.asShadow(null));
        }

        if (canProbeAi()) {
            items.add(UItem.asHeader("Live Diagnostics"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_AI_PROBE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_stats,
                    probingAi ? "Probing AI Provider..." : "Run AI Provider Health Probe",
                    "Test live Gemini key slots and model fallback chain",
                    null));
            items.add(UItem.asShadow(null));
        }

        List<EveAdminModels.SystemServiceStatus> visible = getFilteredServices();
        items.add(UItem.asHeader("Service Statuses (" + visible.size() + ")"));
        if (visible.isEmpty()) {
            items.add(UItem.asShadow(forbidden
                    ? "Permission required to view service statuses."
                    : (searchQuery.trim().isEmpty()
                        ? "No service status entries returned."
                        : "No services matching \"" + searchQuery.trim() + "\".")));
        } else {
            for (int i = 0; i < visible.size(); i++) {
                EveAdminModels.SystemServiceStatus s = visible.get(i);
                String statusLower = s.status != null ? s.status.toLowerCase(Locale.US) : "";
                IconBackgroundColors bg;
                int iconRes;
                String badge;
                if (statusLower.contains("verified") || statusLower.contains("ok") || statusLower.contains("healthy") || statusLower.contains("online") || statusLower.contains("up")) {
                    bg = IconBackgroundColors.GREEN;
                    iconRes = R.drawable.msg_select;
                    badge = "Verified";
                } else if (statusLower.contains("configured") && !statusLower.contains("unconfigured")) {
                    bg = IconBackgroundColors.BLUE;
                    iconRes = R.drawable.msg_info;
                    badge = "Configured";
                } else if (statusLower.contains("warn") || statusLower.contains("degrad")) {
                    bg = IconBackgroundColors.ORANGE;
                    iconRes = R.drawable.msg_warning;
                    badge = "Degraded";
                } else {
                    bg = IconBackgroundColors.RED;
                    iconRes = R.drawable.msg_close;
                    badge = formatStatusBadge(s.status);
                }

                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_SERVICE_ID + i,
                        bg.top, bg.bottom,
                        iconRes,
                        friendlyServiceName(s.name),
                        s.detail != null && !s.detail.isEmpty() ? s.detail : "No detail reported",
                        badge));
            }
            items.add(UItem.asShadow("Statuses reflect real-time Worker checks for D1, Firebase Auth, storage bindings, and AI configuration."));
        }

        if (!forbidden && (!timelineEntries.isEmpty() || !loading)) {
            items.add(UItem.asHeader("Operations Timeline"));
            items.add(UItem.asSlideView(new String[]{"All", "Crashes", "AI Fails", "Admin"}, timelineFilterIndex, idx -> {
                if (idx != null && idx >= TIMELINE_ALL && idx <= TIMELINE_ADMIN_ACTION && idx != timelineFilterIndex) {
                    timelineFilterIndex = idx;
                    updateList();
                }
            }));
            List<EveAdminModels.OperationTimelineEntry> visibleTimeline = getFilteredTimeline();
            if (visibleTimeline.isEmpty()) {
                items.add(UItem.asShadow("No operations events matching this filter."));
            } else {
                int maxTimeline = Math.min(30, visibleTimeline.size());
                for (int i = 0; i < maxTimeline; i++) {
                    EveAdminModels.OperationTimelineEntry entry = visibleTimeline.get(i);
                    IconBackgroundColors bg;
                    int iconRes;
                    String catLabel;
                    if ("crash".equalsIgnoreCase(entry.category)) {
                        bg = IconBackgroundColors.RED;
                        iconRes = R.drawable.msg_warning;
                        catLabel = "Crash";
                    } else if ("generation_failure".equalsIgnoreCase(entry.category)) {
                        bg = IconBackgroundColors.ORANGE;
                        iconRes = R.drawable.msg_bot;
                        catLabel = "AI Fail";
                    } else {
                        bg = IconBackgroundColors.BLUE;
                        iconRes = R.drawable.msg_log;
                        catLabel = "Admin";
                    }
                    String sub = entry.subtitle;
                    if (!TextUtils.isEmpty(entry.actorOrSource)) {
                        sub = sub.isEmpty() ? entry.actorOrSource : (entry.actorOrSource + " \u2022 " + sub);
                    }
                    String timeLabel = entry.timestamp > 0 ? EveAdminUiChrome.formatDateTime(entry.timestamp) : catLabel;
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            BASE_TIMELINE_ID + i,
                            bg.top, bg.bottom,
                            iconRes,
                            !TextUtils.isEmpty(entry.title) ? entry.title : catLabel,
                            sub,
                            timeLabel));
                }
                items.add(UItem.asShadow("Crashes, AI generation failures, and admin audit events merged chronologically."));
            }
        }
    }

    private List<EveAdminModels.OperationTimelineEntry> getFilteredTimeline() {
        List<EveAdminModels.OperationTimelineEntry> byCat = filterTimelineEntries(timelineEntries, timelineFilterIndex);
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return byCat;
        List<EveAdminModels.OperationTimelineEntry> out = new ArrayList<>();
        for (EveAdminModels.OperationTimelineEntry e : byCat) {
            if (e.title.toLowerCase(Locale.US).contains(q)
                    || e.subtitle.toLowerCase(Locale.US).contains(q)
                    || e.actorOrSource.toLowerCase(Locale.US).contains(q)
                    || e.category.toLowerCase(Locale.US).contains(q)) {
                out.add(e);
            }
        }
        return out;
    }

    private List<EveAdminModels.SystemServiceStatus> getFilteredServices() {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return serviceStatuses;
        List<EveAdminModels.SystemServiceStatus> out = new ArrayList<>();
        for (EveAdminModels.SystemServiceStatus s : serviceStatuses) {
            String name = friendlyServiceName(s.name).toLowerCase(Locale.US);
            String detail = s.detail != null ? s.detail.toLowerCase(Locale.US) : "";
            String st = s.status != null ? s.status.toLowerCase(Locale.US) : "";
            if (name.contains(q) || detail.contains(q) || st.contains(q)) {
                out.add(s);
            }
        }
        return out;
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_AI_PROBE) {
            if (canProbeAi()) {
                runAiProbe();
            }
        } else if ((item.id == ID_DEPLOYMENT_VERSION || item.id == ID_DEPLOYMENT_MIGRATION || item.id == ID_DEPLOYMENT_AI) && deploymentStatus != null) {
            showAlert("Live Deployment Status",
                    "Worker Version: " + deploymentStatus.workerVersion
                    + "\nLatest Migration: " + (!TextUtils.isEmpty(deploymentStatus.latestMigration) ? deploymentStatus.latestMigration : "None")
                    + "\nApplied Migrations: " + deploymentStatus.appliedMigrationsCount
                    + "\nActive AI Model: " + deploymentStatus.activeAiModel
                    + "\nThinking Level: " + deploymentStatus.activeAiThinkingLevel);
        } else if (item.id >= BASE_TIMELINE_ID) {
            int tIdx = item.id - BASE_TIMELINE_ID;
            List<EveAdminModels.OperationTimelineEntry> visibleTimeline = getFilteredTimeline();
            if (tIdx >= 0 && tIdx < visibleTimeline.size()) {
                EveAdminModels.OperationTimelineEntry e = visibleTimeline.get(tIdx);
                showAlert(e.title,
                        "Category: " + EveAdminUiChrome.formatActionTitle(e.category)
                        + "\nSeverity: " + EveAdminUiChrome.formatActionTitle(e.severity)
                        + "\nSource: " + (!TextUtils.isEmpty(e.actorOrSource) ? e.actorOrSource : "-")
                        + (e.timestamp > 0 ? "\nTime: " + EveAdminUiChrome.formatDateTime(e.timestamp) : "")
                        + (!TextUtils.isEmpty(e.subtitle) ? "\n\n" + e.subtitle : ""));
            }
        } else if (item.id >= BASE_SERVICE_ID && item.id < BASE_TIMELINE_ID) {
            int idx = item.id - BASE_SERVICE_ID;
            List<EveAdminModels.SystemServiceStatus> visible = getFilteredServices();
            if (idx >= 0 && idx < visible.size()) {
                EveAdminModels.SystemServiceStatus s = visible.get(idx);
                showAlert(friendlyServiceName(s.name) + " (" + formatStatusBadge(s.status) + ")", s.detail);
            }
        }
    }

    private void runAiProbe() {
        if (probingAi || destroyed) return;
        probingAi = true;
        updateList();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject obj) {
                if (destroyed) return;
                probingAi = false;
                updateList();
                if (obj == null) {
                    showAlert("AI Provider Probe", "No response received from AI health endpoint.");
                    return;
                }
                StringBuilder sb = new StringBuilder();
                sb.append("Primary Model: ").append(obj.optString("primaryModel", "-")).append('\n');
                String working = obj.optString("workingModel", "");
                sb.append("Working Model: ").append(working.isEmpty() || "null".equals(working) ? "None available" : working).append('\n');
                JSONArray slots = obj.optJSONArray("slots");
                if (slots != null && slots.length() > 0) {
                    sb.append('\n');
                    for (int i = 0; i < slots.length(); i++) {
                        JSONObject slot = slots.optJSONObject(i);
                        if (slot == null) continue;
                        sb.append("• ").append(slot.optString("slot", "Key"))
                                .append(": ").append(slot.optBoolean("ok", false) ? "Healthy" : slot.optString("providerStatus", "Failed"))
                                .append(" (").append(slot.optInt("latencyMs", 0)).append(" ms)");
                        String msg = slot.optString("message", "");
                        if (!msg.isEmpty() && !"Healthy".equalsIgnoreCase(msg)) {
                            sb.append(" — ").append(msg);
                        }
                        sb.append('\n');
                    }
                }
                showAlert("AI Provider Health Probe", sb.toString().trim());
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                probingAi = false;
                updateList();
                BulletinFactory.of(EveAdminSystemHealthFragment.this).createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.checkAiHealth(token)));
    }

    private static String friendlyServiceName(String raw) {
        if (raw == null) return "Service";
        switch (raw.toLowerCase(Locale.US)) {
            case "backend": return "Backend Worker API";
            case "database": return "Cloudflare D1 Database";
            case "firebase": return "Firebase Authentication";
            case "firestore": return "Cloud Firestore";
            case "messaging": return "FCM Push Messaging";
            case "media": return "Media Storage";
            case "r2": return "Cloudflare R2 Bucket";
            case "ai": return "AI Generation Engine";
            default: return EveAdminUiChrome.formatActionTitle(raw);
        }
    }

    private static String formatStatusBadge(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "Unknown";
        return EveAdminUiChrome.formatActionTitle(raw);
    }

    private void showAlert(String title, String message) {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }
}
