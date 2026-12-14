package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.view.View;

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

    private static final int MENU_SEARCH = 1;
    private static final int ID_RETRY = 101;
    private static final int ID_AI_PROBE = 201;
    private static final int BASE_SERVICE_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private List<EveAdminModels.SystemServiceStatus> serviceStatuses;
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

    private void reload() {
        if (destroyed) return;
        loading = serviceStatuses.isEmpty();
        forbidden = false;
        errorText = "";
        if (loading) {
            updateList();
        }
        EveAdminRepository.ResultCallback<List<EveAdminModels.SystemServiceStatus>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.SystemServiceStatus>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.SystemServiceStatus> data) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = false;
                        errorText = "";
                        autoSync.markSynced();
                        serviceStatuses = data != null ? data : Collections.emptyList();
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
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchSystemHealth(token)));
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
            return;
        }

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
        } else if (item.id >= BASE_SERVICE_ID) {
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
