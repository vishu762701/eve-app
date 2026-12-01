package org.telegram.ui.eve.admin;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;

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
    private String errorText = "";
    private boolean destroyed = false;

    public EveAdminMaintenanceConfigFragment() {
        this(EveAdminRepository.getInstance().getCachedAppConfig(), null);
    }

    public EveAdminMaintenanceConfigFragment(
            @Nullable EveAdminModels.AppConfigModel initialConfig,
            @Nullable Runnable onSaved) {
        this.config = initialConfig != null
                ? initialConfig
                : new EveAdminModels.AppConfigModel(1, false, "", "draft");
        this.onSaved = onSaved;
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
                config.maintenanceMode ? "Under maintenance" : "Online",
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
        fragmentView = chrome.rootView;
        reload(false);
        return chrome.rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (hasLoadedOnce && !skipNextResumeReload) {
            reload(true);
        }
        skipNextResumeReload = false;
    }

    private boolean skipNextResumeReload;

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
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
                        errorText = "";
                        if (data != null) {
                            config = data;
                        }
                        if (simpleActionBar != null) {
                            simpleActionBar.setSubtitle(config.maintenanceMode ? "Under maintenance" : "Online");
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load app configuration.";
                        if (hasLoadedOnce) {
                            BulletinFactory.of(EveAdminMaintenanceConfigFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && !hasLoadedOnce && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Config", errorText, () -> reload(false));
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
            simpleActionBar.setSubtitle(config.maintenanceMode ? "Under maintenance" : "Online");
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
                    "Retry Loading Settings",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && !hasLoadedOnce) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("App Control & Releases"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_MAINTENANCE,
                config.maintenanceMode ? IconBackgroundColors.RED.top : IconBackgroundColors.GREEN.top,
                config.maintenanceMode ? IconBackgroundColors.RED.bottom : IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_settings,
                "Maintenance",
                !TextUtils.isEmpty(config.maintenanceEta)
                        ? ("ETA: " + config.maintenanceEta)
                        : (config.maintenanceMode ? "Student sign-in & attempts blocked" : "Students have full access"),
                config.maintenanceMode ? "Under maintenance" : "Online"));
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
        int enabledCount = 0;
        for (Boolean v : config.aiEnabledProviders.values()) {
            if (Boolean.TRUE.equals(v)) enabledCount++;
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_AI_FACTORY,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_bot,
                "AI Test Factory",
                providerLabel(config.aiProvider) + " • " + (config.aiTimeoutMs / 1000) + "s • " + enabledCount + " enabled",
                providerLabel(config.aiProvider)));
        String cleanCh = EveAdminConfigSubScreens.normalizeTelegramUsername(config.officialTelegramChannelUsername);
        String cleanSup = EveAdminConfigSubScreens.normalizeTelegramUsername(config.officialTelegramSupportUsername);
        String chSummary = !TextUtils.isEmpty(cleanCh) ? ("@" + cleanCh) : "No channel";
        String supSummary = !TextUtils.isEmpty(cleanSup) ? ("@" + cleanSup) : "No support";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_TELEGRAM_LINKS,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_channel,
                "Telegram Links",
                chSummary + " • " + supSummary,
                "Configure"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Pages & Audit"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_LEGAL_COPY,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.msg_info,
                "Legal & App Copy",
                "About EVE, Privacy Policy, Terms & Community Link",
                "Open"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_HUB_CHANGE_HISTORY,
                IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                R.drawable.msg_log,
                "Change History",
                "Audit log of configuration and legal copy edits",
                "View"));
        items.add(UItem.asShadow(EveAdminConfigSubScreens.formatUpdatedFooter(
                config,
                "Tap any category above to edit settings with individual save & validation.")));
    }

    private void onClick(UItem item, View view, int pos, float x, float y) {
        if (item.id == ID_RETRY) {
            reload(false);
        } else if (item.id == ID_HUB_MAINTENANCE) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.MaintenanceSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_UPDATES) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.AppUpdatesSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_PUBLISHING) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.ExamPublishingSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_AI_FACTORY) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.AiFactorySubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_TELEGRAM_LINKS) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.TelegramLinksSubFragment(config, this::onSubConfigSaved));
        } else if (item.id == ID_HUB_LEGAL_COPY) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminConfigSubScreens.LegalCopyHubSubFragment());
        } else if (item.id == ID_HUB_CHANGE_HISTORY) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminAuditLogFragment(true));
        }
    }

    private static String providerLabel(String provider) {
        if ("openrouter".equalsIgnoreCase(provider)) return "OpenRouter";
        if ("groq".equalsIgnoreCase(provider)) return "Groq";
        if ("openai".equalsIgnoreCase(provider)) return "OpenAI";
        if ("gemini".equalsIgnoreCase(provider)) return "Gemini";
        return "Auto Failover";
    }
}
