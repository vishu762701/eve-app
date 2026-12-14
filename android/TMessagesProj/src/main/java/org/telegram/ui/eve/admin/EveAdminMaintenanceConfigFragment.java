package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.RadioButtonCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Locale;

/**
 * 7-row Telegram Settings hub for Maintenance & App Config:
 *   1. Maintenance
 *   2. App Updates
 *   3. Exam Publishing
 *   4. AI Test Factory
 *   5. Telegram Links
 *   6. Legal & App Copy
 *   7. Change History
 */
public class EveAdminMaintenanceConfigFragment extends BaseFragment {

    private static final int ID_RETRY = 100;
    private static final int ID_HUB_MAINTENANCE = 101;
    private static final int ID_HUB_UPDATES = 102;
    private static final int ID_HUB_PUBLISHING = 103;
    private static final int ID_HUB_AI_FACTORY = 104;
    private static final int ID_HUB_TELEGRAM_LINKS = 105;
    private static final int ID_HUB_LEGAL_COPY = 106;
    private static final int ID_HUB_CHANGE_HISTORY = 107;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable
    private final Runnable onSaved;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EveAdminModels.AppConfigModel config;
    private boolean loading = true;
    private boolean hasLoadedOnce = false;
    private boolean forbidden = false;
    private String errorText = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(() -> reload(hasLoadedOnce));
    private boolean savingPublish = false;

    public EveAdminMaintenanceConfigFragment() {
        this(EveAdminRepository.getInstance().getCachedAppConfig(), null);
    }

    public EveAdminMaintenanceConfigFragment(
            @Nullable EveAdminModels.AppConfigModel initialConfig,
            @Nullable Runnable onSaved) {
        EveAdminModels.AppConfigModel resolved = initialConfig != null
                ? initialConfig
                : repo.getCachedAppConfig();
        boolean hasCache = resolved != null;
        this.config = resolved != null
                ? resolved
                : new EveAdminModels.AppConfigModel(1, false, "", "draft");
        this.onSaved = onSaved;
        this.hasLoadedOnce = hasCache;
        this.loading = !hasCache;
    }

    public static boolean isMaintenanceEffectivelyActive(@Nullable EveAdminModels.AppConfigModel cfg) {
        return isMaintenanceEffectivelyActive(cfg, System.currentTimeMillis());
    }

    public static boolean isMaintenanceEffectivelyActive(@Nullable EveAdminModels.AppConfigModel cfg, long nowMs) {
        return cfg != null && cfg.maintenanceMode && (cfg.maintenanceEndAt == 0L || cfg.maintenanceEndAt > nowMs);
    }

    static String formatRemainingCompact(long remainingMs) {
        if (remainingMs <= 0L) {
            return "0m";
        }
        long totalMinutes = (remainingMs + 59_999L) / 60_000L;
        long days = totalMinutes / (24L * 60L);
        long hours = (totalMinutes % (24L * 60L)) / 60L;
        long mins = totalMinutes % 60L;
        if (days > 0L) {
            return hours > 0L ? (days + "d " + hours + "h") : (days + "d");
        }
        if (hours > 0L) {
            return mins > 0L ? (hours + "h " + mins + "m") : (hours + "h");
        }
        return mins + "m";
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
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        Theme.ResourcesProvider rp = getResourceProvider();

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                "Maintenance & App Config",
                isMaintenanceEffectivelyActive(config) ? "Under maintenance" : "Online",
                true,
                false,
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
        if (!initialRefreshGate.isWaitingForInitialTransition() && hasLoadedOnce && !skipNextResumeReload) {
            reload(true);
        }
        skipNextResumeReload = false;
    }

    private boolean skipNextResumeReload;

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload(boolean silent) {
        if (!silent) {
            loading = true;
            errorText = "";
            updateList();
        }
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed) return;
                        loading = false;
                        hasLoadedOnce = true;
                        forbidden = false;
                        errorText = "";
                        if (data != null) {
                            config = data;
                        }
                        if (simpleActionBar != null) {
                            simpleActionBar.setSubtitle(isMaintenanceEffectivelyActive(config) ? "Under maintenance" : "Online");
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        forbidden = EveAdminUiChrome.isPermissionDenied(httpStatus, message);
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load app configuration.";
                        if (hasLoadedOnce) {
                            BulletinFactory.of(EveAdminMaintenanceConfigFragment.this).createErrorBulletin(errorText).show();
                        } else if (simpleActionBar != null && forbidden) {
                            simpleActionBar.setSubtitle("Permission required");
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && !hasLoadedOnce && !errorText.isEmpty()) {
                chrome.showErrorState(
                        forbidden ? "Permission Required" : "Couldn't Load Config",
                        forbidden ? "Your admin role does not include permission to view or edit app config." : errorText,
                        () -> reload(false));
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void onSubConfigSaved(EveAdminModels.AppConfigModel updated) {
        skipNextResumeReload = true;
        if (updated != null) {
            config = updated;
        }
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(isMaintenanceEffectivelyActive(config) ? "Under maintenance" : "Online");
        }
        updateList();
        if (onSaved != null) {
            onSaved.run();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty() && !hasLoadedOnce) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    forbidden ? "Permission Required" : "Retry Loading Settings",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
            return;
        }

        if (loading && !hasLoadedOnce) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("App Control & Releases"));
        long nowMs = System.currentTimeMillis();
        boolean maintActive = isMaintenanceEffectivelyActive(config, nowMs);
        String maintSub;
        if (maintActive && config.maintenanceEndAt > nowMs) {
            maintSub = "Active • " + formatRemainingCompact(config.maintenanceEndAt - nowMs)
                    + " left • Ends " + EveAdminUiChrome.formatDateTime(config.maintenanceEndAt);
        } else if (maintActive) {
            maintSub = "Student access blocked";
        } else {
            maintSub = "Students have full access";
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_MAINTENANCE,
                maintActive ? IconBackgroundColors.RED.top : IconBackgroundColors.GREEN.top,
                maintActive ? IconBackgroundColors.RED.bottom : IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_settings,
                "Maintenance",
                maintSub,
                maintActive ? "Active" : "Online"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_UPDATES,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_download,
                "App Updates",
                "Latest v" + config.latestVersionCode + " • Minimum v" + config.minSupportedVersionCode,
                "v" + config.latestVersionCode));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_PUBLISHING,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_folders,
                "Exam Publishing",
                "Default publish mode for Inherit exams",
                "live".equalsIgnoreCase(config.defaultPublishMode) ? "Live" : "Draft"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Services & Integrations"));
        String activeModelLabel = !TextUtils.isEmpty(config.aiModel) ? config.aiModel : "gemini-3.8-flash";
        String thinkingLabel = formatThinkingLevelLabel(config.aiThinkingLevel);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_AI_FACTORY,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_bot,
                "AI Test Factory",
                activeModelLabel + " • " + thinkingLabel + " • " + (config.aiTimeoutMs / 1000) + "s",
                "Gemini"));
        String cleanSup = EveAdminConfigSubScreens.normalizeTelegramUsername(config.officialTelegramSupportUsername);
        String supSummary = !TextUtils.isEmpty(cleanSup) ? ("Support @" + cleanSup) : "Official support username";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_TELEGRAM_LINKS,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_channel,
                "Telegram Links",
                supSummary,
                !TextUtils.isEmpty(cleanSup) ? ("@" + cleanSup) : "Set"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Pages & Audit"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_LEGAL_COPY,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.msg_info,
                "About",
                "About EVE, Privacy Policy & Terms of Service",
                "Open"));
        if (EveAdminUiChrome.hasAnyCachedAdminRight(
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                EveAdminModels.RIGHT_MANAGE_CONFIG)) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_HUB_CHANGE_HISTORY,
                    IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_log,
                    "Change History",
                    "Audit log of configuration edits",
                    "View"));
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int pos, float x, float y) {
        if (item.id == ID_RETRY) {
            reload(false);
        } else if (item.id == ID_HUB_MAINTENANCE) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.MaintenanceSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_UPDATES) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.AppUpdatesSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_PUBLISHING) {
            showExamPublishingSheet();
        } else if (item.id == ID_HUB_AI_FACTORY) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.AiFactorySubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_TELEGRAM_LINKS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.TelegramLinksSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_LEGAL_COPY) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.LegalCopyHubSubFragment());
        } else if (item.id == ID_HUB_CHANGE_HISTORY) {
            if (EveAdminUiChrome.hasAnyCachedAdminRight(
                    EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                    EveAdminModels.RIGHT_MANAGE_CONFIG)) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminAuditLogFragment(true));
            }
        }
    }

    private void showExamPublishingSheet() {
        Activity act = getParentActivity();
        if (act == null || savingPublish) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        String currentMode = "live".equalsIgnoreCase(config.defaultPublishMode) ? "live" : "draft";

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(12));

        TextView titleView = new TextView(act);
        titleView.setText("Default Exam Publishing");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        titleView.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(12), AndroidUtilities.dp(22), AndroidUtilities.dp(2));
        root.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subtitleView = new TextView(act);
        subtitleView.setText("Applies to new exams set to Inherit mode");
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        subtitleView.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        subtitleView.setPadding(AndroidUtilities.dp(22), 0, AndroidUtilities.dp(22), AndroidUtilities.dp(10));
        root.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        BottomSheet[] sheetHolder = new BottomSheet[1];

        RadioButtonCell draftCell = new RadioButtonCell(act, true);
        draftCell.setBackground(Theme.getSelectorDrawable(false));
        draftCell.setTextAndValue(
                "Draft (Recommended)",
                "New exams stay hidden until published",
                false,
                "draft".equals(currentMode));
        draftCell.setOnClickListener(v -> {
            if (sheetHolder[0] != null) sheetHolder[0].dismiss();
            savePublishMode("draft", currentMode);
        });
        root.addView(draftCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        RadioButtonCell liveCell = new RadioButtonCell(act, true);
        liveCell.setBackground(Theme.getSelectorDrawable(false));
        liveCell.setTextAndValue(
                "Live",
                "New exams are visible to students immediately",
                false,
                "live".equals(currentMode));
        liveCell.setOnClickListener(v -> {
            if (sheetHolder[0] != null) sheetHolder[0].dismiss();
            savePublishMode("live", currentMode);
        });
        root.addView(liveCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
        builder.setCustomView(root);
        BottomSheet sheet = builder.create();
        sheetHolder[0] = sheet;
        showDialog(sheet);
    }

    private void savePublishMode(String targetMode, String currentMode) {
        if (savingPublish || destroyed) {
            return;
        }
        if (targetMode.equals(currentMode)) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.contact_check,
                    "Exam publishing is already set to " + ("live".equals(targetMode) ? "Live" : "Draft")).show();
            return;
        }
        savingPublish = true;
        JSONObject patch = new JSONObject();
        try {
            patch.put("default_publish_mode", targetMode);
        } catch (Exception ignored) {
        }
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed) return;
                        savingPublish = false;
                        onSubConfigSaved(data);
                        BulletinFactory.of(EveAdminMaintenanceConfigFragment.this).createSimpleBulletin(
                                R.raw.contact_check,
                                "Exam publishing saved: " + ("live".equals(targetMode) ? "Live" : "Draft")).show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        savingPublish = false;
                        BulletinFactory.of(EveAdminMaintenanceConfigFragment.this).createErrorBulletin(
                                !TextUtils.isEmpty(message) ? message : "Unable to update exam publishing mode.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.updateAppConfigPatch(token, patch)));
    }

    private static String formatThinkingLevelLabel(String level) {
        if ("minimal".equalsIgnoreCase(level)) return "Minimal";
        if ("low".equalsIgnoreCase(level)) return "Low";
        if ("high".equalsIgnoreCase(level)) return "High";
        return "Medium";
    }
}
