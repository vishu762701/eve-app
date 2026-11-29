package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Full-screen Telegram Settings-style Maintenance Mode & App Config editor.
 */
public class EveAdminMaintenanceConfigFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;
    private static final int MAX_MESSAGE_CHARS = 1000;
    private static final String DEFAULT_MAINTENANCE_MSG =
            "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";

    private static final int ID_MAINTENANCE_SWITCH = 101;
    private static final int ID_MIN_VERSION_INPUT = 201;
    private static final int ID_MESSAGE_INPUT = 301;
    private static final int ID_MODE_LIVE = 401;
    private static final int ID_MODE_PAUSED = 402;
    private static final int ID_MODE_DRAFT = 403;
    private static final int ID_AI_AUTO = 420;
    private static final int ID_AI_OPENROUTER = 421;
    private static final int ID_AI_GROQ = 422;
    private static final int ID_AI_OPENAI = 423;
    private static final int ID_AI_GEMINI = 424;
    private static final int ID_AI_MODEL_INPUT = 425;
    private static final int ID_TG_CHANNEL_INPUT = 451;
    private static final int ID_TG_SUPPORT_INPUT = 452;
    private static final int ID_LEGAL_ABOUT = 461;
    private static final int ID_LEGAL_PRIVACY = 462;
    private static final int ID_LEGAL_TERMS = 463;
    private static final int ID_SAVE_BUTTON = 501;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Runnable onSaved;

    private UniversalRecyclerView listView;
    private LinearLayout minVersionCard;
    private EditTextBoldCursor minVersionInput;
    private LinearLayout messageCard;
    private EditTextBoldCursor messageInput;
    private TextView charCountView;
    private LinearLayout aiModelCard;
    private EditTextBoldCursor aiModelInput;
    private LinearLayout tgChannelCard;
    private EditTextBoldCursor tgChannelInput;
    private LinearLayout tgSupportCard;
    private EditTextBoldCursor tgSupportInput;

    private boolean maintenanceMode;
    private int minSupportedVersionCode;
    private String maintenanceMessage;
    private String defaultPublishMode;
    private String aiProvider;
    private String aiModel;
    private String officialTelegramChannelUsername;
    private String officialTelegramSupportUsername;
    private EveAdminModels.AppConfigModel loadedBaseline;
    private boolean saving = false;
    private boolean destroyed = false;

    public EveAdminMaintenanceConfigFragment() {
        this(EveAdminRepository.getInstance().getCachedAppConfig(), null);
    }

    public EveAdminMaintenanceConfigFragment(
            @Nullable EveAdminModels.AppConfigModel initialConfig,
            @Nullable Runnable onSaved) {
        EveAdminModels.AppConfigModel cfg = initialConfig != null
                ? initialConfig
                : new EveAdminModels.AppConfigModel(1, false, DEFAULT_MAINTENANCE_MSG, "paused");
        this.maintenanceMode = cfg.maintenanceMode;
        this.minSupportedVersionCode = Math.max(1, cfg.minSupportedVersionCode);
        this.maintenanceMessage = !cfg.maintenanceMessage.isEmpty() ? cfg.maintenanceMessage : DEFAULT_MAINTENANCE_MSG;
        this.defaultPublishMode = normalizeMode(cfg.defaultPublishMode);
        this.aiProvider = normalizeAiProvider(cfg.aiProvider);
        this.aiModel = cfg.aiModel != null ? cfg.aiModel : "";
        this.officialTelegramChannelUsername = cfg.officialTelegramChannelUsername != null ? cfg.officialTelegramChannelUsername : "";
        this.officialTelegramSupportUsername = cfg.officialTelegramSupportUsername != null ? cfg.officialTelegramSupportUsername : "";
        this.loadedBaseline = cfg;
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

        buildInputViews(context, rp);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                "Maintenance & App Config",
                maintenanceMode ? "Maintenance Active" : "App is Online",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_SAVE) {
                            saveConfig();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
        }

        fragmentView = chrome.rootView;
        loadLatestConfig();
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void buildInputViews(Context context, Theme.ResourcesProvider rp) {
        minVersionCard = new LinearLayout(context);
        minVersionCard.setOrientation(LinearLayout.VERTICAL);
        minVersionCard.setPadding(dp(20), dp(12), dp(20), dp(12));

        TextView minLabel = new TextView(context);
        minLabel.setText("Minimum Supported Version Code");
        minLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        minLabel.setTypeface(AndroidUtilities.bold());
        minLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        minVersionCard.addView(minLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        minVersionInput = new EditTextBoldCursor(context);
        minVersionInput.setHint("e.g. 73039");
        minVersionInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        minVersionInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        minVersionInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        minVersionInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        minVersionInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        minVersionInput.setBackground(null);
        minVersionInput.setText(String.valueOf(minSupportedVersionCode));
        minVersionCard.addView(minVersionInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        messageCard = new LinearLayout(context);
        messageCard.setOrientation(LinearLayout.VERTICAL);
        messageCard.setPadding(dp(20), dp(12), dp(20), dp(12));

        LinearLayout headerRow = new LinearLayout(context);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView msgLabel = new TextView(context);
        msgLabel.setText("Maintenance Banner Message");
        msgLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        msgLabel.setTypeface(AndroidUtilities.bold());
        msgLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        headerRow.addView(msgLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        charCountView = new TextView(context);
        charCountView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        charCountView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        headerRow.addView(charCountView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        messageCard.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        messageInput = new EditTextBoldCursor(context);
        messageInput.setHint(DEFAULT_MAINTENANCE_MSG);
        messageInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        messageInput.setSingleLine(false);
        messageInput.setMinLines(3);
        messageInput.setGravity(Gravity.TOP | Gravity.START);
        messageInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        messageInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        messageInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        messageInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        messageInput.setBackground(null);
        messageInput.setFilters(new InputFilter[] { new InputFilter.LengthFilter(MAX_MESSAGE_CHARS) });
        messageInput.setText(maintenanceMessage);
        updateCharCounter(maintenanceMessage.length());
        messageInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                maintenanceMessage = s != null ? s.toString() : "";
                updateCharCounter(maintenanceMessage.length());
            }
        });
        messageCard.addView(messageInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        tgChannelCard = new LinearLayout(context);
        tgChannelCard.setOrientation(LinearLayout.VERTICAL);
        tgChannelCard.setPadding(dp(20), dp(12), dp(20), dp(12));

        TextView tgChLabel = new TextView(context);
        tgChLabel.setText("Official Telegram Channel (@username)");
        tgChLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        tgChLabel.setTypeface(AndroidUtilities.bold());
        tgChLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        tgChannelCard.addView(tgChLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        tgChannelInput = new EditTextBoldCursor(context);
        tgChannelInput.setHint("@eve_official (optional)");
        tgChannelInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        tgChannelInput.setSingleLine(true);
        tgChannelInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        tgChannelInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        tgChannelInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        tgChannelInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        tgChannelInput.setBackground(null);
        tgChannelInput.setText(officialTelegramChannelUsername);
        tgChannelCard.addView(tgChannelInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        tgSupportCard = new LinearLayout(context);
        tgSupportCard.setOrientation(LinearLayout.VERTICAL);
        tgSupportCard.setPadding(dp(20), dp(12), dp(20), dp(12));

        TextView tgSupLabel = new TextView(context);
        tgSupLabel.setText("Official Support (@username)");
        tgSupLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        tgSupLabel.setTypeface(AndroidUtilities.bold());
        tgSupLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        tgSupportCard.addView(tgSupLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        tgSupportInput = new EditTextBoldCursor(context);
        tgSupportInput.setHint("@eve_support (optional)");
        tgSupportInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        tgSupportInput.setSingleLine(true);
        tgSupportInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        tgSupportInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        tgSupportInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        tgSupportInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        tgSupportInput.setBackground(null);
        tgSupportInput.setText(officialTelegramSupportUsername);
        tgSupportCard.addView(tgSupportInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        aiModelCard = new LinearLayout(context);
        aiModelCard.setOrientation(LinearLayout.VERTICAL);
        aiModelCard.setPadding(dp(20), dp(12), dp(20), dp(12));

        TextView aiModelLabel = new TextView(context);
        aiModelLabel.setText("AI Model ID (Optional Override)");
        aiModelLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        aiModelLabel.setTypeface(AndroidUtilities.bold());
        aiModelLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        aiModelCard.addView(aiModelLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        aiModelInput = new EditTextBoldCursor(context);
        aiModelInput.setHint("e.g. google/gemini-2.5-pro, llama-3.3-70b-versatile, gpt-4o-mini");
        aiModelInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        aiModelInput.setSingleLine(true);
        aiModelInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        aiModelInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        aiModelInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        aiModelInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        aiModelInput.setBackground(null);
        aiModelInput.setText(aiModel);
        aiModelCard.addView(aiModelInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void updateCharCounter(int len) {
        if (charCountView != null) {
            charCountView.setText(len + " / " + MAX_MESSAGE_CHARS);
        }
    }

    private void loadLatestConfig() {
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (destroyed || data == null) return;
                        loadedBaseline = data;
                        maintenanceMode = data.maintenanceMode;
                        minSupportedVersionCode = Math.max(1, data.minSupportedVersionCode);
                        maintenanceMessage = !data.maintenanceMessage.isEmpty() ? data.maintenanceMessage : DEFAULT_MAINTENANCE_MSG;
                        defaultPublishMode = normalizeMode(data.defaultPublishMode);
                        aiProvider = normalizeAiProvider(data.aiProvider);
                        aiModel = data.aiModel != null ? data.aiModel : "";
                        officialTelegramChannelUsername = data.officialTelegramChannelUsername != null ? data.officialTelegramChannelUsername : "";
                        officialTelegramSupportUsername = data.officialTelegramSupportUsername != null ? data.officialTelegramSupportUsername : "";
                        if (minVersionInput != null) {
                            minVersionInput.setText(String.valueOf(minSupportedVersionCode));
                        }
                        if (messageInput != null) {
                            messageInput.setText(maintenanceMessage);
                        }
                        if (aiModelInput != null) {
                            aiModelInput.setText(aiModel);
                        }
                        if (tgChannelInput != null) {
                            tgChannelInput.setText(officialTelegramChannelUsername);
                        }
                        if (tgSupportInput != null) {
                            tgSupportInput.setText(officialTelegramSupportUsername);
                        }
                        if (simpleActionBar != null) {
                            simpleActionBar.setSubtitle(maintenanceMode ? "Maintenance Active" : "App is Online");
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        String err = message != null && !message.trim().isEmpty() ? message : "Unable to refresh settings.";
                        EveErrorReporter.reportAsyncFailure("EveAdminMaintenanceConfigFragment", "fetchAppConfig", err, httpStatus);
                        BulletinFactory.of(EveAdminMaintenanceConfigFragment.this).createErrorBulletin(err).show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Status & Maintenance"));
        UItem maintSwitch = UItem.asButtonCheck(
                ID_MAINTENANCE_SWITCH,
                "Maintenance Mode",
                maintenanceMode ? "Maintenance Active — Students Blocked" : "App is Online");
        maintSwitch.checked = maintenanceMode;
        items.add(maintSwitch);
        items.add(UItem.asShadow("When enabled, student sign-in and mock tests show the maintenance banner below."));

        items.add(UItem.asHeader("Minimum Supported Version"));
        items.add(UItem.asCustom(ID_MIN_VERSION_INPUT, minVersionCard));
        items.add(UItem.asShadow("Students running an app versionCode lower than this number will be prompted to update."));

        items.add(UItem.asHeader("Maintenance Banner"));
        items.add(UItem.asCustom(ID_MESSAGE_INPUT, messageCard));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Default Exam Publish Mode"));
        UItem liveOpt = UItem.asRadio(ID_MODE_LIVE, "Live");
        liveOpt.checked = "live".equals(defaultPublishMode);
        UItem pausedOpt = UItem.asRadio(ID_MODE_PAUSED, "Paused");
        pausedOpt.checked = "paused".equals(defaultPublishMode);
        UItem draftOpt = UItem.asRadio(ID_MODE_DRAFT, "Draft");
        draftOpt.checked = "draft".equals(defaultPublishMode);
        items.add(liveOpt);
        items.add(pausedOpt);
        items.add(draftOpt);
        items.add(UItem.asShadow("Default visibility applied when an exam uses 'Inherit' publish mode."));

        items.add(UItem.asHeader("AI Test Factory Provider & Model"));
        UItem aiAuto = UItem.asRadio(ID_AI_AUTO, "Auto Failover (OpenRouter → Groq → OpenAI → Gemini)");
        aiAuto.checked = "auto".equals(aiProvider);
        UItem aiOr = UItem.asRadio(ID_AI_OPENROUTER, "OpenRouter");
        aiOr.checked = "openrouter".equals(aiProvider);
        UItem aiGroq = UItem.asRadio(ID_AI_GROQ, "Groq");
        aiGroq.checked = "groq".equals(aiProvider);
        UItem aiOpenAi = UItem.asRadio(ID_AI_OPENAI, "OpenAI");
        aiOpenAi.checked = "openai".equals(aiProvider);
        UItem aiGemini = UItem.asRadio(ID_AI_GEMINI, "Gemini");
        aiGemini.checked = "gemini".equals(aiProvider);
        items.add(aiAuto);
        items.add(aiOr);
        items.add(aiGroq);
        items.add(aiOpenAi);
        items.add(aiGemini);
        items.add(UItem.asCustom(ID_AI_MODEL_INPUT, aiModelCard));
        items.add(UItem.asShadow("Leave Model ID blank to use the selected provider's fast frontier default."));

        items.add(UItem.asHeader("Official Telegram Offload (Optional)"));
        items.add(UItem.asCustom(ID_TG_CHANNEL_INPUT, tgChannelCard));
        items.add(UItem.asCustom(ID_TG_SUPPORT_INPUT, tgSupportCard));
        items.add(UItem.asShadow("When set and Telegram Chat is connected, Home Announcements and Help & Support open directly in native Telegram ChatActivity."));

        UItem saveBtn = UItem.asButton(ID_SAVE_BUTTON, R.drawable.ic_ab_done, saving ? "Saving..." : "Save Configuration");
        saveBtn.accent = true;
        saveBtn.enabled = !saving;
        items.add(saveBtn);
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Legal & App Copy"));
        items.add(UItem.asButton(ID_LEGAL_ABOUT, R.drawable.msg_info, "Edit About EVE"));
        items.add(UItem.asButton(ID_LEGAL_PRIVACY, R.drawable.settings_privacy, "Edit Privacy Policy"));
        items.add(UItem.asButton(ID_LEGAL_TERMS, R.drawable.settings_policy, "Edit Terms of Service"));
        items.add(UItem.asShadow("Student-facing About, Privacy Policy, and Terms pages served from the backend."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_MAINTENANCE_SWITCH:
                maintenanceMode = !maintenanceMode;
                if (simpleActionBar != null) {
                    simpleActionBar.setSubtitle(maintenanceMode ? "Maintenance Active" : "App is Online");
                }
                updateList();
                break;
            case ID_MODE_LIVE:
                defaultPublishMode = "live";
                updateList();
                break;
            case ID_MODE_PAUSED:
                defaultPublishMode = "paused";
                updateList();
                break;
            case ID_MODE_DRAFT:
                defaultPublishMode = "draft";
                updateList();
                break;
            case ID_AI_AUTO:
                aiProvider = "auto";
                updateList();
                break;
            case ID_AI_OPENROUTER:
                aiProvider = "openrouter";
                updateList();
                break;
            case ID_AI_GROQ:
                aiProvider = "groq";
                updateList();
                break;
            case ID_AI_OPENAI:
                aiProvider = "openai";
                updateList();
                break;
            case ID_AI_GEMINI:
                aiProvider = "gemini";
                updateList();
                break;
            case ID_LEGAL_ABOUT:
                presentFragment(new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_ABOUT, "About EVE"));
                break;
            case ID_LEGAL_PRIVACY:
                presentFragment(new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_PRIVACY, "Privacy Policy"));
                break;
            case ID_LEGAL_TERMS:
                presentFragment(new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_TERMS, "Terms of Service"));
                break;
            case ID_SAVE_BUTTON:
                saveConfig();
                break;
        }
    }

    private void saveConfig() {
        if (saving || destroyed) return;
        int minVer = 1;
        if (minVersionInput != null && minVersionInput.getText() != null) {
            try {
                minVer = Math.max(1, Integer.parseInt(minVersionInput.getText().toString().trim()));
            } catch (Throwable ignored) {
                // Invalid numeric input is immediately surfaced to the admin via BulletinFactory below.
                BulletinFactory.of(this).createErrorBulletin("Enter a valid minimum version code.").show();
                return;
            }
        }
        String rawMsg = messageInput != null && messageInput.getText() != null
                ? messageInput.getText().toString().trim()
                : maintenanceMessage.trim();
        if (rawMsg.isEmpty()) {
            rawMsg = DEFAULT_MAINTENANCE_MSG;
        }

        final int finalMinVer = minVer;
        final String finalMsg = rawMsg;
        final String finalMode = normalizeMode(defaultPublishMode);
        final boolean finalMaint = maintenanceMode;
        final String finalTgChannel = tgChannelInput != null && tgChannelInput.getText() != null
                ? tgChannelInput.getText().toString().trim()
                : officialTelegramChannelUsername;
        final String finalTgSupport = tgSupportInput != null && tgSupportInput.getText() != null
                ? tgSupportInput.getText().toString().trim()
                : officialTelegramSupportUsername;
        final String finalAiProvider = normalizeAiProvider(aiProvider);
        final String finalAiModel = aiModelInput != null && aiModelInput.getText() != null
                ? aiModelInput.getText().toString().trim()
                : aiModel;

        StringBuilder diff = new StringBuilder();
        EveAdminModels.AppConfigModel prev = loadedBaseline != null
                ? loadedBaseline
                : new EveAdminModels.AppConfigModel(1, false, DEFAULT_MAINTENANCE_MSG, "paused");
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", prev.maintenanceMode ? "ON" : "OFF", finalMaint ? "ON" : "OFF");
        EveAdminUiChrome.appendConfigDiffLine(diff, "Min Version", prev.minSupportedVersionCode, finalMinVer);
        EveAdminUiChrome.appendConfigDiffLine(diff, "Default Publish", prev.defaultPublishMode, finalMode);
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Message", prev.maintenanceMessage, finalMsg);
        EveAdminUiChrome.appendConfigDiffLine(diff, "AI Provider", prev.aiProvider, finalAiProvider);
        EveAdminUiChrome.appendConfigDiffLine(diff, "AI Model", prev.aiModel, finalAiModel);
        EveAdminUiChrome.appendConfigDiffLine(diff, "Telegram Channel", prev.officialTelegramChannelUsername, finalTgChannel);
        EveAdminUiChrome.appendConfigDiffLine(diff, "Telegram Support", prev.officialTelegramSupportUsername, finalTgSupport);

        EveAdminUiChrome.showConfigSafetyConfirmDialog(
                this,
                "Confirm App & Maintenance Changes",
                diff.toString(),
                "Save Config",
                () -> {
                    saving = true;
                    updateList();
                    EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                            new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                                @Override
                                public void onSuccess(EveAdminModels.AppConfigModel data) {
                                    if (destroyed) return;
                                    saving = false;
                                    BulletinFactory.of(EveAdminMaintenanceConfigFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check, "Configuration saved.").show();
                                    if (onSaved != null) {
                                        onSaved.run();
                                    }
                                    finishFragment();
                                }

                                @Override
                                public void onError(String message, int httpStatus) {
                                    if (destroyed) return;
                                    saving = false;
                                    updateList();
                                    String err = message != null && !message.trim().isEmpty() ? message : "Unable to save configuration.";
                                    EveErrorReporter.reportAsyncFailure("EveAdminMaintenanceConfigFragment", "saveConfig", err, httpStatus);
                                    BulletinFactory.of(EveAdminMaintenanceConfigFragment.this).createErrorBulletin(err).show();
                                }
                            };
                    repo.runWithAdminToken(cb, token -> {
                        EveAdminModels.AppConfigModel updated = repo.updateAppConfig(
                                token, finalMinVer, finalMaint, finalMsg, finalMode, finalTgChannel, finalTgSupport,
                                finalAiProvider, finalAiModel);
                        org.telegram.ui.eve.exams.EveExamRepository.getInstance().fetchAppConfig(null);
                        repo.postSuccess(cb, updated);
                    });
                });
    }

    private static String normalizeAiProvider(String raw) {
        String lower = raw != null ? raw.trim().toLowerCase(Locale.US) : "auto";
        if ("openrouter".equals(lower) || "groq".equals(lower) || "openai".equals(lower) || "gemini".equals(lower)) {
            return lower;
        }
        return "auto";
    }

    private static String normalizeMode(String raw) {
        String lower = raw != null ? raw.trim().toLowerCase(Locale.US) : "paused";
        if ("live".equals(lower) || "draft".equals(lower) || "paused".equals(lower)) {
            return lower;
        }
        return "paused";
    }
}
