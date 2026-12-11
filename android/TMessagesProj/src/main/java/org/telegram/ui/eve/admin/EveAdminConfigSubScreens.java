package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.RadioButtonCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Focused Telegram-native sub-screens for EVE App Configuration (Sub-Screens 1-6).
 * Every sub-screen uses a single ActionBar checkmark (MENU_SAVE), unsaved-changes guard,
 * loading/saving feedback, opaque header backdrop, and audit metadata footer.
 */
public final class EveAdminConfigSubScreens {

    private static final int MENU_SAVE = 1;
    private static final int MAX_MAINT_MESSAGE_CHARS = 200;
    private static final Pattern TELEGRAM_USERNAME_REGEX = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]{4,31}$");

    public interface OnConfigSaved {
        void onSaved(EveAdminModels.AppConfigModel updated);
    }

    private EveAdminConfigSubScreens() {
    }

    public static String normalizeTelegramUsername(@Nullable String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        String lower = cleaned.toLowerCase(Locale.US);
        if (lower.startsWith("https://www.t.me/")) {
            cleaned = cleaned.substring("https://www.t.me/".length());
        } else if (lower.startsWith("http://www.t.me/")) {
            cleaned = cleaned.substring("http://www.t.me/".length());
        } else if (lower.startsWith("https://t.me/")) {
            cleaned = cleaned.substring("https://t.me/".length());
        } else if (lower.startsWith("http://t.me/")) {
            cleaned = cleaned.substring("http://t.me/".length());
        } else if (lower.startsWith("t.me/")) {
            cleaned = cleaned.substring("t.me/".length());
        }
        int qIdx = cleaned.indexOf('?');
        if (qIdx >= 0) {
            cleaned = cleaned.substring(0, qIdx);
        }
        while (cleaned.startsWith("/") || cleaned.startsWith("@")) {
            cleaned = cleaned.substring(1).trim();
        }
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        return cleaned;
    }

    public static boolean isValidTelegramUsernameOrEmpty(@Nullable String normalized) {
        return normalized == null || normalized.isEmpty() || TELEGRAM_USERNAME_REGEX.matcher(normalized).matches();
    }

    private static LinearLayout createLabeledInputCard(
            Context context, Theme.ResourcesProvider rp, @Nullable String label, EditTextBoldCursor input) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(10), dp(18), dp(12));
        if (!TextUtils.isEmpty(label)) {
            TextView tv = new TextView(context);
            tv.setText(label);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            card.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        }
        card.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return card;
    }

    private static LinearLayout createInputCard(Context context, Theme.ResourcesProvider rp, EditTextBoldCursor input) {
        return createLabeledInputCard(context, rp, null, input);
    }

    private static EditTextBoldCursor createInput(
            Context context, Theme.ResourcesProvider rp, String hint, String value, int inputType) {
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        et.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        et.setBackground(null);
        et.setText(value != null ? value : "");
        return et;
    }

    private static void savePatch(
            BaseFragment host,
            JSONObject patch,
            String okMessage,
            @Nullable OnConfigSaved callback,
            Runnable onBefore,
            Runnable onAfterSuccess,
            Runnable onAfterError) {
        if (onBefore != null) onBefore.run();
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel data) {
                        if (host == null || host.isFragmentFinishing()) return;
                        if (onAfterSuccess != null) onAfterSuccess.run();
                        AndroidUtilities.hideKeyboard(host.getFragmentView());
                        if (callback != null && data != null) {
                            callback.onSaved(data);
                        }
                        EveAdminUiChrome.safeFinishWithBulletin(host, okMessage);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (host == null || host.isFragmentFinishing()) return;
                        if (onAfterError != null) onAfterError.run();
                        BulletinFactory.of(host).createErrorBulletin(
                                !TextUtils.isEmpty(message) ? message : "Unable to save settings.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.updateAppConfigPatch(token, patch)));
    }

    private static int getInstalledVersionCode(Context ctx) {
        if (ctx == null) return 1;
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Throwable ignored) {
            return 1;
        }
    }

    private static String getInstalledVersionName(Context ctx) {
        if (ctx == null) return "";
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi != null && !TextUtils.isEmpty(pi.versionName) ? pi.versionName.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String providerDisplayName(String key) {
        if ("openrouter".equals(key)) return "OpenRouter";
        if ("groq".equals(key)) return "Groq";
        if ("openai".equals(key)) return "OpenAI";
        if ("gemini".equals(key)) return "Gemini";
        return "Auto Failover";
    }

    private static String modelPlaceholderForProvider(String provider) {
        if ("openrouter".equals(provider)) return "e.g. openrouter/free";
        if ("groq".equals(provider)) return "e.g. llama-3.3-70b-versatile";
        if ("openai".equals(provider)) return "e.g. gpt-4o-mini";
        if ("gemini".equals(provider)) return "e.g. gemini-2.5-flash";
        return "Default chain (or model ID)";
    }

    // =========================================================================
    // Sub-Screen 1 — Maintenance
    // =========================================================================
    public static final class MaintenanceSubFragment extends BaseFragment {
        private static final int ID_TOGGLE = 101;
        private static final int ID_MSG = 102;
        private static final int ID_ETA_PRESETS = 103;
        private static final int ID_END = 105;
        private static final int ID_NOTICE_TONE = 107;
        private static final int ID_TIMER_STYLE = 108;
        private static final int ID_BYPASS = 109;
        private static final int ID_VISUAL = 110;
        private static final int ID_PREVIEW_SCREEN = 111;
        private static final int ID_POOL_ADD = 116;
        private static final int ID_POOL_CLEAR = 117;
        private static final int ID_POOL_ITEM_BASE = 1000;
        private static final int MAX_POOL_ITEMS = 20;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private EveTelegramAvatarPicker visualPicker;
        private LinearLayout msgCard;
        private EditTextBoldCursor msgInput;
        private TextView msgCounter;
        private HorizontalScrollView etaPresetScroll;

        private boolean maintenanceMode;
        private String maintenanceMessage;
        private String maintenanceEta;
        private long maintenanceStartAt;
        private long maintenanceEndAt;
        private String bannerType;
        private String timerStyle;
        private boolean adminBypass;
        private String maintenanceAvatarUrl;
        private String maintenanceAvatarEmoji;
        private final ArrayList<String> baselinePool = new ArrayList<>();
        private final ArrayList<String> maintenanceAvatarPool = new ArrayList<>();
        private int replacePoolIndex = -1;
        private boolean saving = false;
        private boolean destroyed = false;

        public MaintenanceSubFragment(EveAdminModels.AppConfigModel cfg, OnConfigSaved onSaved) {
            this.baseline = cfg != null ? cfg : new EveAdminModels.AppConfigModel(1, false, "", "draft");
            this.onSaved = onSaved;
            this.maintenanceMode = this.baseline.maintenanceMode;
            this.maintenanceMessage = this.baseline.maintenanceMessage;
            this.maintenanceStartAt = this.baseline.maintenanceStartAt;
            this.maintenanceEndAt = this.baseline.maintenanceEndAt;
            this.maintenanceEta = this.maintenanceEndAt > 0L
                    ? EveAdminUiChrome.formatDateTime(this.maintenanceEndAt)
                    : "";
            this.bannerType = this.baseline.maintenanceBannerType;
            this.timerStyle = org.telegram.ui.eve.auth.EveBackendClient.normalizeMaintenanceTimerStyle(this.baseline.maintenanceTimerStyle);
            this.adminBypass = this.baseline.maintenanceAdminBypass;
            this.maintenanceAvatarUrl = this.baseline.maintenanceAvatarUrl != null ? this.baseline.maintenanceAvatarUrl : "";
            this.maintenanceAvatarEmoji = this.baseline.maintenanceAvatarEmoji != null ? this.baseline.maintenanceAvatarEmoji : "";
            if (this.baseline.maintenanceAvatarPool != null && !this.baseline.maintenanceAvatarPool.isEmpty()) {
                this.baselinePool.addAll(this.baseline.maintenanceAvatarPool);
            } else if (!this.maintenanceAvatarEmoji.isEmpty()) {
                this.baselinePool.add(this.maintenanceAvatarEmoji);
            }
            this.maintenanceAvatarPool.addAll(this.baselinePool);
        }

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            destroyed = false;
            setHasOwnBackground(true);
            Theme.ResourcesProvider rp = getResourceProvider();

            msgCard = new LinearLayout(context);
            msgCard.setOrientation(LinearLayout.VERTICAL);
            msgCard.setPadding(dp(18), dp(12), dp(18), dp(10));
            msgInput = createInput(context, rp, "Message shown to students during maintenance...",
                    maintenanceMessage, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            msgInput.setSingleLine(false);
            msgInput.setMinLines(3);
            msgInput.setMaxLines(5);
            msgInput.setGravity(Gravity.TOP | Gravity.START);
            msgInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_MAINT_MESSAGE_CHARS)});
            msgCard.addView(msgInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            msgCounter = new TextView(context);
            msgCounter.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            msgCounter.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            msgCounter.setGravity(Gravity.END);
            msgCounter.setText(maintenanceMessage.length() + " / " + MAX_MAINT_MESSAGE_CHARS);
            msgCard.addView(msgCounter, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 8));
            msgCard.addView(buildNoticeTemplateStrip(context, rp),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            msgInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    maintenanceMessage = s != null ? s.toString() : "";
                    if (msgCounter != null) {
                        msgCounter.setText(maintenanceMessage.trim().length() + " / " + MAX_MAINT_MESSAGE_CHARS);
                    }
                    updateSubtitle();
                }
            });

            etaPresetScroll = buildEtaPresetStrip(context, rp);

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "Maintenance", "", true, true,
                    this::fillItems, this::onClick,
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) {
                            if (id == -1) handleBack();
                            else if (id == MENU_SAVE) save();
                        }
                    }, null);
            listView = chrome.listView;
            visualPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
                @Override
                public void onAvatarCaptured(byte[] imageBytes, String mimeType, @Nullable Bitmap previewBitmap) {
                    uploadMaintenanceVisual(imageBytes, mimeType, null);
                }

                @Override
                public void onAnimatedEmojiAvatarCaptured(
                        long documentId, int[] backgroundColors, byte[] fallbackPngBytes, String mimeType, @Nullable Bitmap previewBitmap) {
                    String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                    applyPickedPoolDescriptor(descriptor);
                }

                @Override
                public void onAnimatedStickerAvatarCaptured(
                        long stickersetId, long stickersetAccessHash, @Nullable String stickersetShortName, long stickerId,
                        int[] backgroundColors, byte[] fallbackPngBytes, String mimeType, @Nullable Bitmap previewBitmap) {
                    String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                            stickersetId, stickersetAccessHash, stickersetShortName, stickerId, backgroundColors, null);
                    applyPickedPoolDescriptor(descriptor);
                }

                @Override
                public void onAvatarRemoved() {
                    removeMaintenanceVisual();
                }
            });
            visualPicker.setHideBackgroundPicker(true);
            if (simpleActionBar != null) {
                SimpleActionBarMenu menu = simpleActionBar.createMenu();
                menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
            }
            updateSubtitle();
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }

        private boolean isDirty() {
            return maintenanceMode != baseline.maintenanceMode
                    || !maintenanceMessage.trim().equals(baseline.maintenanceMessage.trim())
                    || !maintenanceEta.trim().equals(baseline.maintenanceEta.trim())
                    || maintenanceStartAt != baseline.maintenanceStartAt
                    || maintenanceEndAt != baseline.maintenanceEndAt
                    || !bannerType.equals(baseline.maintenanceBannerType)
                    || !timerStyle.equals(org.telegram.ui.eve.auth.EveBackendClient.normalizeMaintenanceTimerStyle(baseline.maintenanceTimerStyle))
                    || adminBypass != baseline.maintenanceAdminBypass
                    || !maintenanceAvatarPool.equals(baselinePool);
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            long nowMs = System.currentTimeMillis();
            boolean effectivelyActive = maintenanceMode && (maintenanceEndAt == 0L || maintenanceEndAt > nowMs);
            simpleActionBar.setSubtitle(isDirty() ? "Unsaved changes" : (effectivelyActive ? "Currently under maintenance" : "Currently online"));
        }

        private HorizontalScrollView buildNoticeTemplateStrip(Context context, Theme.ResourcesProvider rp) {
            HorizontalScrollView scroll = new HorizontalScrollView(context);
            scroll.setHorizontalScrollBarEnabled(false);
            scroll.setClipToPadding(false);
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            int blueBg = Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.12f);
            int blueTxt = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
            row.addView(makePresetChip(context, "Server Upgrade", blueTxt, blueBg, () ->
                    applyNoticeTemplate("We are upgrading EVE servers for faster mock tests. Back shortly!")));
            row.addView(makePresetChip(context, "Adding New Tests", blueTxt, blueBg, () ->
                    applyNoticeTemplate("Adding fresh mock tests and question banks. Check back soon!")));
            row.addView(makePresetChip(context, "Quick Fix", blueTxt, blueBg, () ->
                    applyNoticeTemplate("Applying a quick stability fix. Everything will be back up soon.")));
            scroll.addView(row);
            return scroll;
        }

        private void applyNoticeTemplate(String templateText) {
            if (msgInput != null) {
                msgInput.setText(templateText);
                msgInput.setSelection(msgInput.length());
            } else {
                maintenanceMessage = templateText;
                updateSubtitle();
            }
        }

        @Override
        public boolean onBackPressed(boolean invoked) {
            if (invoked && isDirty()) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
                return false;
            }
            return super.onBackPressed(invoked);
        }

        private void handleBack() {
            if (isDirty()) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            } else {
                finishFragment();
            }
        }

        private HorizontalScrollView buildEtaPresetStrip(Context context, Theme.ResourcesProvider rp) {
            HorizontalScrollView scroll = new HorizontalScrollView(context);
            scroll.setHorizontalScrollBarEnabled(false);
            scroll.setClipToPadding(false);
            scroll.setPadding(dp(14), dp(10), dp(14), dp(10));
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            int blueBg = Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.12f);
            int blueTxt = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
            int redTxt = Theme.getColor(Theme.key_text_RedBold, rp);
            int redBg = Theme.multAlpha(redTxt, 0.10f);

            row.addView(makePresetChip(context, "+15m", blueTxt, blueBg, () -> applyRelativeEtaMinutes(15)));
            row.addView(makePresetChip(context, "+30m", blueTxt, blueBg, () -> applyRelativeEtaMinutes(30)));
            row.addView(makePresetChip(context, "+1h", blueTxt, blueBg, () -> applyRelativeEtaMinutes(60)));
            row.addView(makePresetChip(context, "+2h", blueTxt, blueBg, () -> applyRelativeEtaMinutes(120)));
            row.addView(makePresetChip(context, "Pick Time", blueTxt, blueBg, this::pickEndDateTime));
            row.addView(makePresetChip(context, "Clear", redTxt, redBg, this::clearEtaSchedule, true));
            scroll.addView(row);
            return scroll;
        }

        private TextView makePresetChip(Context context, String label, int textColor, int bgColor, Runnable action) {
            return makePresetChip(context, label, textColor, bgColor, action, false);
        }

        private TextView makePresetChip(Context context, String label, int textColor, int bgColor, Runnable action, boolean isLast) {
            TextView tv = new TextView(context);
            tv.setText(label);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setTextColor(textColor);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(12), dp(7), dp(12), dp(7));
            tv.setBackground(Theme.AdaptiveRipple.filledRect(bgColor, 10));
            tv.setOnClickListener(v -> {
                if (!saving) {
                    action.run();
                }
            });
            LinearLayout.LayoutParams lp = LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, isLast ? 0 : 8, 0);
            tv.setLayoutParams(lp);
            return tv;
        }

        private void applyRelativeEtaMinutes(int minutes) {
            maintenanceStartAt = 0L;
            maintenanceEndAt = System.currentTimeMillis() + minutes * 60_000L;
            maintenanceEta = EveAdminUiChrome.formatDateTime(maintenanceEndAt);
            refresh();
        }

        private void clearEtaSchedule() {
            maintenanceStartAt = 0L;
            maintenanceEndAt = 0L;
            maintenanceEta = "";
            refresh();
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            items.add(UItem.asHeader("Maintenance Status"));
            items.add(UItem.asCheck(ID_TOGGLE, "Enable Maintenance Mode").setChecked(maintenanceMode));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PREVIEW_SCREEN,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_openprofile,
                    "Preview Student Screen",
                    "Inspect exact screen with unsaved edits",
                    "Preview"));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Student Notice"));
            items.add(UItem.asCustom(ID_MSG, msgCard));
            boolean isUrgent = "warning".equals(bannerType);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_NOTICE_TONE,
                    isUrgent ? IconBackgroundColors.RED.top : IconBackgroundColors.BLUE.top,
                    isUrgent ? IconBackgroundColors.RED.bottom : IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_info,
                    "Notice Tone",
                    isUrgent ? "Urgent warning tone for critical downtime" : "Calm info tone for scheduled upgrades",
                    isUrgent ? "Urgent" : "Info"));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("ETA Countdown & Auto-Reopen"));
            long nowMs = System.currentTimeMillis();
            String endSub;
            if (maintenanceEndAt > nowMs) {
                endSub = "Auto-reopens " + EveAdminUiChrome.formatDateTime(maintenanceEndAt);
            } else if (maintenanceMode && maintenanceEndAt > 0L) {
                endSub = "Selected time is in the past";
            } else {
                endSub = "No timer scheduled";
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_END, IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom, R.drawable.msg_calendar2,
                    "End Date & Time", endSub, maintenanceEndAt > nowMs ? "Change" : "Pick"));
            items.add(UItem.asCustom(ID_ETA_PRESETS, etaPresetScroll));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TIMER_STYLE,
                    IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.msg_recent,
                    "Timer Style",
                    timerStylePreviewExample(timerStyle),
                    timerStyleShortLabel(timerStyle)));
            items.add(UItem.asShadow(null));

            String poolSummary = maintenanceAvatarPool.isEmpty()
                    ? "Default visual"
                    : (maintenanceAvatarPool.size() == 1
                            ? "1 visual active"
                            : (maintenanceAvatarPool.size() + " visuals active"));
            items.add(UItem.asHeader("Random Sticker & Emoji Pool • " + poolSummary));
            for (int i = 0; i < maintenanceAvatarPool.size(); i++) {
                String itemDesc = maintenanceAvatarPool.get(i);
                EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(itemDesc);
                String label;
                if (spec != null && spec.isSticker) {
                    label = "Sticker #" + (i + 1);
                } else if (spec != null) {
                    label = "Animated Emoji #" + (i + 1);
                } else {
                    label = "Emoji #" + (i + 1) + " (" + itemDesc + ")";
                }
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        ID_POOL_ITEM_BASE + i,
                        "maint_pool_" + i,
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                "eve_maint_pool_" + i,
                                label,
                                "Tap to preview, replace, or remove",
                                null,
                                itemDesc,
                                4,
                                "#" + (i + 1),
                                EveAdminUiChrome.AvatarRowCell.BADGE_BLUE,
                                true)));
            }
            if (maintenanceAvatarPool.size() < MAX_POOL_ITEMS) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_POOL_ADD,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_sticker,
                        "Add Sticker / Emoji to Pool",
                        maintenanceAvatarPool.isEmpty()
                                ? "Curate stickers or emojis shown randomly"
                                : (poolSummary + " • Random per reopen"),
                        maintenanceAvatarPool.isEmpty() ? "Default visual" : poolSummary));
            }
            if (!maintenanceAvatarPool.isEmpty()) {
                items.add(UItem.asButton(ID_POOL_CLEAR, R.drawable.msg_delete, "Clear Visual Pool").red());
            }

            boolean hasPhotoFallback = !TextUtils.isEmpty(maintenanceAvatarUrl);
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    ID_VISUAL,
                    "maintenance_visual",
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            "eve_maintenance_visual",
                            "Static Photo Fallback",
                            hasPhotoFallback ? "Shown only if stickers cannot load" : "Optional photo fallback (uses Telegram duck if empty)",
                            maintenanceAvatarUrl,
                            "",
                            4,
                            hasPhotoFallback ? "Photo" : "Default",
                            EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL,
                            false)));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Admin Access"));
            items.add(UItem.asButtonCheck(ID_BYPASS, "Admin Bypass", "Admins and owners can still open the app")
                    .setChecked(adminBypass));
            items.add(UItem.asShadow(null));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            if (item.id == ID_TOGGLE) {
                confirmToggleMaintenance();
            } else if (item.id == ID_PREVIEW_SCREEN) {
                launchLocalStudentPreview();
            } else if (item.id == ID_NOTICE_TONE) {
                showNoticeToneSheet();
            } else if (item.id == ID_TIMER_STYLE) {
                showTimerStyleSheet();
            } else if (item.id == ID_END) {
                pickEndDateTime();
            } else if (item.id == ID_POOL_ADD) {
                replacePoolIndex = -1;
                if (visualPicker != null) {
                    visualPicker.openEmojiStickerConstructor(null);
                }
            } else if (item.id == ID_POOL_CLEAR) {
                maintenanceAvatarPool.clear();
                maintenanceAvatarEmoji = "";
                refresh();
            } else if (item.id >= ID_POOL_ITEM_BASE && item.id < ID_POOL_ITEM_BASE + maintenanceAvatarPool.size()) {
                openPoolItemOptions(item.id - ID_POOL_ITEM_BASE);
            } else if (item.id == ID_VISUAL) {
                replacePoolIndex = -1;
                if (visualPicker != null) {
                    boolean hasPhotoFallback = !TextUtils.isEmpty(maintenanceAvatarUrl);
                    visualPicker.open(hasPhotoFallback);
                }
            } else if (item.id == ID_BYPASS) {
                adminBypass = !adminBypass;
                refresh();
            }
        }

        private static String timerStyleShortLabel(String style) {
            switch (org.telegram.ui.eve.auth.EveBackendClient.normalizeMaintenanceTimerStyle(style)) {
                case "digital_units": return "Digital Units";
                case "split_columns": return "Split Columns";
                case "compact_inline": return "Compact Inline";
                case "soft_pill": return "Soft Pill";
                case "minimal_bold":
                default:
                    return "Minimal Bold";
            }
        }

        private static String timerStylePreviewExample(String style) {
            switch (org.telegram.ui.eve.auth.EveBackendClient.normalizeMaintenanceTimerStyle(style)) {
                case "digital_units": return "01h 23m 32s";
                case "split_columns": return "HRS / MIN / SEC columns";
                case "compact_inline": return "Back in 01:23:32";
                case "soft_pill": return "Subtle rounded badge";
                case "minimal_bold":
                default:
                    return "01:23:32 (Minimal bold)";
            }
        }

        private void showNoticeToneSheet() {
            Activity act = getParentActivity();
            if (act == null) return;
            Theme.ResourcesProvider rp = getResourceProvider();
            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(0, dp(6), 0, dp(12));

            TextView titleTv = new TextView(act);
            titleTv.setText("Notice Tone");
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            titleTv.setPadding(dp(22), dp(12), dp(22), dp(8));
            root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            BottomSheet[] holder = new BottomSheet[1];
            RadioButtonCell infoCell = new RadioButtonCell(act, true);
            infoCell.setBackground(Theme.getSelectorDrawable(false));
            infoCell.setTextAndValue("Info", "Calm blue tone for scheduled upgrades", false, "info".equals(bannerType));
            infoCell.setOnClickListener(v -> {
                bannerType = "info";
                if (holder[0] != null) holder[0].dismiss();
                refresh();
            });
            root.addView(infoCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            RadioButtonCell warnCell = new RadioButtonCell(act, true);
            warnCell.setBackground(Theme.getSelectorDrawable(false));
            warnCell.setTextAndValue("Urgent", "High-contrast warning for unexpected downtime", false, "warning".equals(bannerType));
            warnCell.setOnClickListener(v -> {
                bannerType = "warning";
                if (holder[0] != null) holder[0].dismiss();
                refresh();
            });
            root.addView(warnCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
            builder.setCustomView(root);
            BottomSheet sheet = builder.create();
            holder[0] = sheet;
            showDialog(sheet);
        }

        private void showTimerStyleSheet() {
            Activity act = getParentActivity();
            if (act == null) return;
            Theme.ResourcesProvider rp = getResourceProvider();
            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(0, dp(6), 0, dp(12));

            TextView titleTv = new TextView(act);
            titleTv.setText("Countdown Timer Style");
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            titleTv.setPadding(dp(22), dp(12), dp(22), dp(8));
            root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            final String[] keys = new String[] {
                    "minimal_bold", "digital_units", "split_columns", "compact_inline", "soft_pill"
            };
            BottomSheet[] holder = new BottomSheet[1];
            for (String key : keys) {
                RadioButtonCell cell = new RadioButtonCell(act, true);
                cell.setBackground(Theme.getSelectorDrawable(false));
                cell.setTextAndValue(timerStyleShortLabel(key), timerStylePreviewExample(key), false, key.equals(timerStyle));
                cell.setOnClickListener(v -> {
                    timerStyle = key;
                    if (holder[0] != null) holder[0].dismiss();
                    refresh();
                });
                root.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
            BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
            builder.setCustomView(root);
            BottomSheet sheet = builder.create();
            holder[0] = sheet;
            showDialog(sheet);
        }

        private void launchLocalStudentPreview() {
            String previewMsg = maintenanceMessage != null ? maintenanceMessage.trim() : "";
            long previewEndAt = maintenanceEndAt > System.currentTimeMillis()
                    ? maintenanceEndAt
                    : (System.currentTimeMillis() + 30 * 60_000L);
            String previewEta = maintenanceEndAt > 0L
                    ? EveAdminUiChrome.formatDateTime(previewEndAt)
                    : "";
            EveAdminUiChrome.safePresentFragment(
                    this,
                    org.telegram.ui.eve.auth.EveMaintenanceFragment.forAdminPreview(
                            previewMsg,
                            previewEta,
                            bannerType,
                            maintenanceAvatarUrl,
                            maintenanceAvatarPool.isEmpty() ? "" : maintenanceAvatarPool.get(0),
                            new ArrayList<>(maintenanceAvatarPool),
                            previewEndAt,
                            timerStyle));
        }

        private void applyPickedPoolDescriptor(@Nullable String descriptor) {
            if (destroyed || TextUtils.isEmpty(descriptor)) {
                replacePoolIndex = -1;
                return;
            }
            String clean = descriptor.trim();
            if (replacePoolIndex >= 0 && replacePoolIndex < maintenanceAvatarPool.size()) {
                int dupIdx = maintenanceAvatarPool.indexOf(clean);
                if (dupIdx >= 0 && dupIdx != replacePoolIndex) {
                    maintenanceAvatarPool.remove(replacePoolIndex);
                } else {
                    maintenanceAvatarPool.set(replacePoolIndex, clean);
                }
            } else if (!maintenanceAvatarPool.contains(clean)) {
                if (maintenanceAvatarPool.size() >= MAX_POOL_ITEMS) {
                    BulletinFactory.of(this).createErrorBulletin("Pool limit reached (max " + MAX_POOL_ITEMS + " visuals).").show();
                    replacePoolIndex = -1;
                    return;
                }
                maintenanceAvatarPool.add(clean);
            }
            replacePoolIndex = -1;
            maintenanceAvatarEmoji = maintenanceAvatarPool.isEmpty() ? "" : maintenanceAvatarPool.get(0);
            refresh();
        }

        private void openPoolItemOptions(int index) {
            Activity act = getParentActivity();
            if (act == null || index < 0 || index >= maintenanceAvatarPool.size()) {
                return;
            }
            String descriptor = maintenanceAvatarPool.get(index);
            org.telegram.ui.ActionBar.BottomSheet.Builder builder =
                    new org.telegram.ui.ActionBar.BottomSheet.Builder(act, false, getResourceProvider());
            builder.setTitle("Visual #" + (index + 1), true);
            CharSequence[] items = new CharSequence[] {
                    "Preview Visual",
                    "Replace Sticker / Emoji",
                    "Remove from Pool"
            };
            int[] icons = new int[] {
                    R.drawable.msg_openprofile,
                    R.drawable.msg_sticker,
                    R.drawable.msg_delete
            };
            builder.setItems(items, icons, (d, which) -> {
                if (which == 0) {
                    showPoolVisualPreviewDialog(index, descriptor);
                } else if (which == 1) {
                    replacePoolIndex = index;
                    if (visualPicker != null) {
                        visualPicker.openEmojiStickerConstructor(descriptor);
                    }
                } else if (which == 2) {
                    maintenanceAvatarPool.remove(index);
                    maintenanceAvatarEmoji = maintenanceAvatarPool.isEmpty() ? "" : maintenanceAvatarPool.get(0);
                    refresh();
                }
            });
            org.telegram.ui.ActionBar.BottomSheet sheet = builder.create();
            if (showDialog(sheet) != null) {
                try {
                    sheet.setItemColor(2,
                            Theme.getColor(Theme.key_text_RedBold, getResourceProvider()),
                            Theme.getColor(Theme.key_text_RedRegular, getResourceProvider()));
                } catch (Throwable ignored) {
                }
            }
        }

        private void showPoolVisualPreviewDialog(int index, String descriptor) {
            Activity act = getParentActivity();
            if (act == null) return;
            Theme.ResourcesProvider rp = getResourceProvider();
            android.widget.FrameLayout container = new android.widget.FrameLayout(act);
            container.setPadding(dp(24), dp(20), dp(24), dp(12));
            EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(descriptor);
            if (spec != null && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
                org.telegram.ui.Components.BackupImageView preview = new org.telegram.ui.Components.BackupImageView(act);
                preview.setAspectFit(true);
                preview.setRoundRadius(0);
                if (spec.isSticker) {
                    int account = org.telegram.messenger.UserConfig.selectedAccount;
                    EveAdminAvatarChrome.resolveStickerDocument(account, spec, doc -> {
                        if (destroyed || doc == null) return;
                        boolean isWebm = org.telegram.messenger.MessageObject.isVideoStickerDocument(doc) || "video/webm".equals(doc.mime_type);
                        boolean isTgs = org.telegram.messenger.MessageObject.isAnimatedStickerDocument(doc, true) || "application/x-tgsticker".equals(doc.mime_type);
                        String ext = isWebm ? "webm" : (isTgs ? "tgs" : "webp");
                        String filter = isWebm ? ("172_172_" + org.telegram.messenger.ImageLoader.AUTOPLAY_FILTER) : "172_172";
                        org.telegram.messenger.SvgHelper.SvgDrawable svgThumb =
                                org.telegram.messenger.DocumentObject.getSvgThumb(doc, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f);
                        org.telegram.messenger.ImageReceiver ir = preview.getImageReceiver();
                        ir.setAspectFit(true);
                        ir.setAllowStartAnimation(true);
                        ir.setAllowStartLottieAnimation(true);
                        ir.setAutoRepeat(1);
                        ir.setAutoRepeatCount(-1);
                        ir.setImage(org.telegram.messenger.ImageLocation.getForDocument(doc), filter, null, null, svgThumb, doc.size, ext, doc, 1);
                    });
                } else {
                    int adaptiveColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                    preview.setEmojiColorFilter(new android.graphics.PorterDuffColorFilter(adaptiveColor, android.graphics.PorterDuff.Mode.SRC_IN));
                    preview.setAnimatedEmojiDrawable(new org.telegram.ui.Components.AnimatedEmojiDrawable(
                            org.telegram.ui.Components.AnimatedEmojiDrawable.CACHE_TYPE_EVE_VISUAL_HD,
                            org.telegram.messenger.UserConfig.selectedAccount, spec.documentId));
                }
                container.addView(preview, LayoutHelper.createFrame(172, 172, Gravity.CENTER));
            } else {
                org.telegram.ui.Components.AnimatedEmojiSpan.TextViewEmojis tv = EveAnimatedEmojiHelper.createEmojiTextView(act);
                tv.setCacheType(org.telegram.ui.Components.AnimatedEmojiDrawable.CACHE_TYPE_EVE_VISUAL_HD);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 112);
                tv.setGravity(Gravity.CENTER);
                EveAnimatedEmojiHelper.bindText(tv, descriptor);
                container.addView(tv, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            }
            AlertDialog.Builder b = new AlertDialog.Builder(act, rp);
            b.setTitle("Visual #" + (index + 1));
            b.setView(container);
            b.setPositiveButton("Close", null);
            showDialog(b.create());
        }

        private void uploadMaintenanceVisual(byte[] bytes, String mimeType, @Nullable String avatarEmojiDescriptor) {
            if (destroyed || saving) return;
            saving = true;
            EveAdminRepository repo = EveAdminRepository.getInstance();
            EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                    new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                        @Override
                        public void onSuccess(EveAdminModels.AppConfigModel data) {
                            if (destroyed) return;
                            saving = false;
                            if (data != null) {
                                maintenanceAvatarUrl = data.maintenanceAvatarUrl != null ? data.maintenanceAvatarUrl : "";
                                maintenanceAvatarEmoji = data.maintenanceAvatarEmoji != null ? data.maintenanceAvatarEmoji : "";
                                if (onSaved != null) {
                                    onSaved.onSaved(data);
                                }
                            }
                            refresh();
                            if (getParentLayout() != null) {
                                BulletinFactory.of(MaintenanceSubFragment.this)
                                        .createSimpleBulletin(R.raw.contact_check, "Maintenance visual updated")
                                        .show();
                            }
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            saving = false;
                            if (getParentLayout() != null) {
                                BulletinFactory.of(MaintenanceSubFragment.this)
                                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to upload maintenance visual.")
                                        .show();
                            }
                        }
                    };
            repo.runWithAdminToken(cb, token -> repo.postSuccess(
                    cb, repo.uploadMaintenanceAvatar(token, bytes, mimeType, avatarEmojiDescriptor)));
        }

        private void removeMaintenanceVisual() {
            if (destroyed || saving) return;
            saving = true;
            EveAdminRepository repo = EveAdminRepository.getInstance();
            EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                    new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                        @Override
                        public void onSuccess(EveAdminModels.AppConfigModel data) {
                            if (destroyed) return;
                            saving = false;
                            maintenanceAvatarUrl = data != null && data.maintenanceAvatarUrl != null ? data.maintenanceAvatarUrl : "";
                            maintenanceAvatarEmoji = data != null && data.maintenanceAvatarEmoji != null ? data.maintenanceAvatarEmoji : "";
                            if (onSaved != null && data != null) {
                                onSaved.onSaved(data);
                            }
                            refresh();
                            if (getParentLayout() != null) {
                                BulletinFactory.of(MaintenanceSubFragment.this)
                                        .createSimpleBulletin(R.raw.ic_delete, "Maintenance visual reset to default")
                                        .show();
                            }
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            saving = false;
                            if (getParentLayout() != null) {
                                BulletinFactory.of(MaintenanceSubFragment.this)
                                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to reset maintenance visual.")
                                        .show();
                            }
                        }
                    };
            repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.deleteMaintenanceAvatar(token)));
        }

        private void confirmToggleMaintenance() {
            Activity act = getParentActivity();
            if (act == null) return;
            final boolean target = !maintenanceMode;
            AlertDialog.Builder b = new AlertDialog.Builder(act, getResourceProvider());
            b.setTitle(target ? "Enable Maintenance Mode?" : "Disable Maintenance Mode?");
            b.setMessage(target
                    ? "Turning Maintenance Mode ON blocks student sign-in/sync and mock-test attempts until turned off (admins stay allowed if Admin Bypass is ON). Save with the top-right checkmark afterward."
                    : "Turning Maintenance Mode OFF restores normal student access once you tap Save.");
            b.setPositiveButton(target ? "Turn ON" : "Turn OFF", (d, w) -> {
                maintenanceMode = target;
                refresh();
            });
            b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            if (target) {
                b.makeRed(AlertDialog.BUTTON_POSITIVE);
            }
            showDialog(b.create());
        }

        private void pickEndDateTime() {
            Activity act = getParentActivity();
            if (act == null) return;
            Calendar cal = Calendar.getInstance();
            if (maintenanceEndAt > 0L) {
                cal.setTimeInMillis(maintenanceEndAt);
            } else {
                cal.add(Calendar.MINUTE, 30);
            }
            new DatePickerDialog(act, (dpView, y, m, d) -> {
                cal.set(Calendar.YEAR, y);
                cal.set(Calendar.MONTH, m);
                cal.set(Calendar.DAY_OF_MONTH, d);
                new TimePickerDialog(act, (tpView, hh, mm) -> {
                    cal.set(Calendar.HOUR_OF_DAY, hh);
                    cal.set(Calendar.MINUTE, mm);
                    cal.set(Calendar.SECOND, 0);
                    cal.set(Calendar.MILLISECOND, 0);
                    maintenanceStartAt = 0L;
                    maintenanceEndAt = cal.getTimeInMillis();
                    maintenanceEta = EveAdminUiChrome.formatDateTime(maintenanceEndAt);
                    refresh();
                }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show();
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show();
        }

        private void refresh() {
            updateSubtitle();
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        }

        private void save() {
            if (saving) return;
            String msg = maintenanceMessage != null ? maintenanceMessage.trim() : "";
            if (msg.length() > MAX_MAINT_MESSAGE_CHARS) {
                BulletinFactory.of(this).createErrorBulletin("Maintenance banner cannot exceed 200 characters.").show();
                return;
            }
            if (maintenanceMode && maintenanceEndAt > 0L && maintenanceEndAt <= System.currentTimeMillis()) {
                BulletinFactory.of(this).createErrorBulletin("Pick a future ETA time or clear ETA for manual mode.").show();
                return;
            }
            String etaText = maintenanceEndAt > 0L ? EveAdminUiChrome.formatDateTime(maintenanceEndAt) : "";
            JSONObject patch = new JSONObject();
            try {
                patch.put("maintenance_mode", maintenanceMode);
                patch.put("maintenance_message", msg);
                patch.put("maintenance_eta", etaText);
                patch.put("maintenance_start_at", 0L);
                patch.put("maintenance_end_at", maintenanceEndAt);
                patch.put("maintenance_banner_type", bannerType);
                patch.put("maintenance_timer_style", timerStyle);
                patch.put("maintenance_admin_bypass", adminBypass);
                JSONArray poolArr = new JSONArray();
                for (String item : maintenanceAvatarPool) {
                    if (item != null && !item.trim().isEmpty()) {
                        poolArr.put(item.trim());
                    }
                }
                patch.put("maintenance_avatar_pool", poolArr);
                patch.put("maintenance_avatar_emoji", maintenanceAvatarPool.isEmpty() ? "" : maintenanceAvatarPool.get(0));
            } catch (Exception ignored) {
            }
            savePatch(this, patch,
                    maintenanceMode ? "Maintenance mode enabled and saved" : "Maintenance settings saved",
                    onSaved,
                    () -> { saving = true; },
                    () -> { if (!destroyed) saving = false; },
                    () -> { if (!destroyed) saving = false; });
        }

        @Override
        public void onResume() {
            super.onResume();
            if (visualPicker != null) visualPicker.onResume();
        }

        @Override
        public void onPause() {
            if (visualPicker != null) visualPicker.onPause();
            super.onPause();
        }

        @Override
        public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
            if (visualPicker != null) visualPicker.onActivityResult(requestCode, resultCode, data);
            super.onActivityResultFragment(requestCode, resultCode, data);
        }

        @Override
        public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
            if (visualPicker != null) visualPicker.onRequestPermissionsResult(requestCode, permissions, grantResults);
            super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
        }

        @Override
        public void onFragmentDestroy() {
            destroyed = true;
            if (visualPicker != null) {
                visualPicker.destroy();
                visualPicker = null;
            }
            super.onFragmentDestroy();
        }
    }

    // =========================================================================
    // Sub-Screen 2 — App Updates
    // =========================================================================
    public static final class AppUpdatesSubFragment extends BaseFragment {
        private static final int ID_INSTALLED = 201;
        private static final int ID_SET_LATEST = 202;
        private static final int ID_FORCE_CURRENT = 203;
        private static final int ID_VERSIONS = 204;
        private static final int ID_DOWNLOAD = 205;
        private static final int ID_TEST_LINK = 206;
        private static final int ID_PREVIEW = 207;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private EditTextBoldCursor latestInput;
        private EditTextBoldCursor minInput;
        private EditTextBoldCursor urlInput;
        private EditTextBoldCursor msgInput;
        private TextView validationView;
        private TextView releaseStatusView;
        private LinearLayout versionsCard;
        private LinearLayout downloadCard;
        private boolean saving = false;
        private boolean destroyed = false;

        public AppUpdatesSubFragment(EveAdminModels.AppConfigModel cfg, OnConfigSaved onSaved) {
            this.baseline = cfg != null ? cfg : new EveAdminModels.AppConfigModel(1, false, "", "draft");
            this.onSaved = onSaved;
        }

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            destroyed = false;
            setHasOwnBackground(true);
            Theme.ResourcesProvider rp = getResourceProvider();

            latestInput = createInput(context, rp, "e.g. 73039",
                    String.valueOf(baseline.latestVersionCode), InputType.TYPE_CLASS_NUMBER);
            minInput = createInput(context, rp, "e.g. 73030",
                    String.valueOf(baseline.minSupportedVersionCode), InputType.TYPE_CLASS_NUMBER);
            urlInput = createInput(context, rp, "https://... or t.me/...",
                    baseline.updateUrl, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            msgInput = createInput(context, rp, "Release notes shown to students...",
                    baseline.updateMessage, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            msgInput.setSingleLine(false);
            msgInput.setMinLines(2);
            msgInput.setMaxLines(4);
            msgInput.setGravity(Gravity.TOP | Gravity.START);
            msgInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(300)});

            TextWatcher dirtyWatcher = new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    updateSubtitle();
                    updateInlineValidation();
                }
            };
            latestInput.addTextChangedListener(dirtyWatcher);
            minInput.addTextChangedListener(dirtyWatcher);
            urlInput.addTextChangedListener(dirtyWatcher);
            msgInput.addTextChangedListener(dirtyWatcher);

            versionsCard = new LinearLayout(context);
            versionsCard.setOrientation(LinearLayout.VERTICAL);
            versionsCard.addView(createLabeledInputCard(context, rp, "Latest Version Code (Soft Prompt)", latestInput),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            versionsCard.addView(createLabeledInputCard(context, rp, "Minimum Supported Version Code (Force Update)", minInput),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            releaseStatusView = new TextView(context);
            releaseStatusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            releaseStatusView.setTypeface(AndroidUtilities.bold());
            releaseStatusView.setPadding(dp(18), dp(2), dp(18), dp(10));
            versionsCard.addView(releaseStatusView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            validationView = new TextView(context);
            validationView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            validationView.setTextColor(Theme.getColor(Theme.key_text_RedBold, rp));
            validationView.setPadding(dp(18), 0, dp(18), dp(10));
            validationView.setVisibility(View.GONE);
            versionsCard.addView(validationView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            downloadCard = new LinearLayout(context);
            downloadCard.setOrientation(LinearLayout.VERTICAL);
            downloadCard.addView(createLabeledInputCard(context, rp, "Update Link (https:// or t.me/)", urlInput),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            downloadCard.addView(createLabeledInputCard(context, rp, "Update Message (Optional)", msgInput),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "App Updates", "", true, false,
                    this::fillItems, this::onClick,
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) {
                            if (id == -1) handleBack();
                            else if (id == MENU_SAVE) save();
                        }
                    }, null);
            listView = chrome.listView;
            if (simpleActionBar != null) {
                simpleActionBar.createMenu().addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
            }
            updateSubtitle();
            updateInlineValidation();
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }

        private String textOf(EditTextBoldCursor et) {
            return et != null && et.getText() != null ? et.getText().toString().trim() : "";
        }

        private static String normalizeUpdateUrl(@Nullable String raw) {
            String trimmed = raw != null ? raw.trim() : "";
            if (trimmed.isEmpty()) return "";
            String lower = trimmed.toLowerCase(Locale.US);
            if (lower.startsWith("https://")) return trimmed;
            if (lower.startsWith("t.me/")) return "https://" + trimmed;
            if (lower.startsWith("http://t.me/")) return "https://" + trimmed.substring("http://".length());
            return trimmed;
        }

        private static boolean isValidUpdateUrl(@Nullable String normalized) {
            if (TextUtils.isEmpty(normalized)) return false;
            String lower = normalized.toLowerCase(Locale.US);
            return lower.startsWith("https://") && normalized.length() > "https://".length();
        }

        private boolean isDirty() {
            return !textOf(latestInput).equals(String.valueOf(baseline.latestVersionCode))
                    || !textOf(minInput).equals(String.valueOf(baseline.minSupportedVersionCode))
                    || !textOf(urlInput).equals(baseline.updateUrl)
                    || !textOf(msgInput).equals(baseline.updateMessage);
        }

        private String computeValidationError() {
            int latestVer;
            int minVer;
            try {
                latestVer = Integer.parseInt(textOf(latestInput));
                minVer = Integer.parseInt(textOf(minInput));
            } catch (NumberFormatException e) {
                return "Enter valid integer version codes (1 or higher).";
            }
            if (minVer < 1 || latestVer < 1) {
                return "Version codes must be 1 or higher.";
            }
            if (minVer > latestVer) {
                return "Minimum (" + minVer + ") cannot exceed Latest (" + latestVer + ").";
            }
            return "";
        }

        static String computeReleaseStatusLabel(int installedVer, int minVer, int latestVer) {
            if (minVer > latestVer || minVer < 1 || latestVer < 1) {
                return "Invalid version targets";
            }
            if (installedVer < minVer) {
                return "Force update active";
            }
            if (installedVer < latestVer) {
                return "Soft update active";
            }
            return "Up to date";
        }

        private void updateInlineValidation() {
            Theme.ResourcesProvider rp = getResourceProvider();
            String err = computeValidationError();
            if (validationView != null) {
                if (err.isEmpty()) {
                    validationView.setVisibility(View.GONE);
                } else {
                    validationView.setText(err);
                    validationView.setVisibility(View.VISIBLE);
                }
            }
            if (releaseStatusView != null) {
                if (!err.isEmpty()) {
                    releaseStatusView.setVisibility(View.GONE);
                } else {
                    int latestVer = Integer.parseInt(textOf(latestInput));
                    int minVer = Integer.parseInt(textOf(minInput));
                    int installed = getInstalledVersionCode(getParentActivity());
                    String status = computeReleaseStatusLabel(installed, minVer, latestVer);
                    releaseStatusView.setText("Status: " + status);
                    int colorKey;
                    if ("Force update active".equals(status)) {
                        colorKey = Theme.key_text_RedBold;
                    } else if ("Soft update active".equals(status)) {
                        colorKey = Theme.key_windowBackgroundWhiteBlueText;
                    } else {
                        colorKey = Theme.key_windowBackgroundWhiteGreenText;
                    }
                    releaseStatusView.setTextColor(Theme.getColor(colorKey, rp));
                    releaseStatusView.setVisibility(View.VISIBLE);
                }
            }
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            simpleActionBar.setSubtitle(isDirty() ? "Unsaved changes" : "Minimum v" + baseline.minSupportedVersionCode + " • Latest v" + baseline.latestVersionCode);
        }

        @Override public boolean onBackPressed(boolean invoked) {
            if (invoked && isDirty()) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
                return false;
            }
            return super.onBackPressed(invoked);
        }

        private void handleBack() {
            if (isDirty()) EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            else finishFragment();
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            int installed = getInstalledVersionCode(getParentActivity());
            String installedName = getInstalledVersionName(getParentActivity());
            String installedSub = !TextUtils.isEmpty(installedName)
                    ? ("v" + installedName + " (code " + installed + ")")
                    : ("versionCode " + installed);
            items.add(UItem.asHeader("Installed Build"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_INSTALLED, IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_info, "Current App Build",
                    installedSub, "v" + installed));
            items.add(UItem.asButton(ID_SET_LATEST, R.drawable.msg_download, "Set Latest to v" + installed));
            items.add(UItem.asButton(ID_FORCE_CURRENT, R.drawable.msg_retry, "Force v" + installed));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Version Targets"));
            items.add(UItem.asCustom(ID_VERSIONS, versionsCard));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Download & Notes"));
            items.add(UItem.asCustom(ID_DOWNLOAD, downloadCard));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TEST_LINK, IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_link, "Test Link",
                    "Verify https:// or t.me/ update URL", "Open"));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Preview"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PREVIEW, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_openin, "Preview Student Prompt",
                    "Inspect exact update dialog shown to students", "Preview"));
            items.add(UItem.asShadow(null));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            if (item.id == ID_SET_LATEST) {
                int installed = getInstalledVersionCode(getParentActivity());
                String codeStr = String.valueOf(installed);
                if (latestInput != null) latestInput.setText(codeStr);
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Latest set to v" + installed).show();
            } else if (item.id == ID_FORCE_CURRENT) {
                int installed = getInstalledVersionCode(getParentActivity());
                String codeStr = String.valueOf(installed);
                if (latestInput != null) latestInput.setText(codeStr);
                if (minInput != null) minInput.setText(codeStr);
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Latest & Minimum set to v" + installed).show();
            } else if (item.id == ID_TEST_LINK) {
                testUpdateLink();
            } else if (item.id == ID_PREVIEW) {
                showStudentPromptPreview();
            }
        }

        private void testUpdateLink() {
            Activity act = getParentActivity();
            if (act == null) return;
            String normalized = normalizeUpdateUrl(textOf(urlInput));
            if (!isValidUpdateUrl(normalized)) {
                BulletinFactory.of(this).createErrorBulletin("Enter a valid https:// or t.me/ link first.").show();
                return;
            }
            Browser.openUrl(act, normalized);
        }

        private void showStudentPromptPreview() {
            Activity act = getParentActivity();
            if (act == null) return;
            String err = computeValidationError();
            if (!err.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin(err).show();
                return;
            }
            int latestVer = Integer.parseInt(textOf(latestInput));
            int minVer = Integer.parseInt(textOf(minInput));
            int installed = getInstalledVersionCode(act);
            boolean forceUpdate = minVer > 1 && installed < minVer;
            boolean softUpdate = !forceUpdate && latestVer > installed;
            if (!forceUpdate && !softUpdate) {
                // Simulate how an older student build sees the prompt
                forceUpdate = minVer > 1;
                installed = Math.max(1, (forceUpdate ? minVer : latestVer) - 1);
            }
            String note = textOf(msgInput);
            String updateMsg = !note.isEmpty()
                    ? note
                    : (forceUpdate
                            ? "This version of EVE is no longer supported. Please update to continue."
                            : "A newer version of EVE is available with fixes and improvements.");
            String url = normalizeUpdateUrl(textOf(urlInput));
            AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider());
            builder.setTitle(forceUpdate ? "Update Required" : "Update Available");
            builder.setMessage(updateMsg + "\n\nInstalled build: v" + installed
                    + "\nTarget build: v" + (forceUpdate ? minVer : latestVer));
            builder.setPositiveButton("Update Now", (d, w) -> {
                if (isValidUpdateUrl(url)) {
                    Browser.openUrl(act, url);
                } else {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Configure an https:// or t.me/ link above to test opening.").show();
                }
            });
            if (!forceUpdate) {
                builder.setNegativeButton("Later", null);
            }
            showDialog(builder.create());
        }

        private void save() {
            if (saving) return;
            String err = computeValidationError();
            if (!err.isEmpty()) {
                updateInlineValidation();
                BulletinFactory.of(this).createErrorBulletin(err).show();
                return;
            }
            int latestVer = Integer.parseInt(textOf(latestInput));
            int minVer = Integer.parseInt(textOf(minInput));
            String rawUrl = textOf(urlInput);
            String url = normalizeUpdateUrl(rawUrl);
            if (!rawUrl.isEmpty() && !isValidUpdateUrl(url)) {
                BulletinFactory.of(this).createErrorBulletin("Update URL must start with https:// or t.me/ (or leave empty).").show();
                return;
            }
            JSONObject patch = new JSONObject();
            try {
                patch.put("minimum_supported_version_code", minVer);
                patch.put("latest_version_code", latestVer);
                patch.put("update_url", url);
                patch.put("update_message", textOf(msgInput));
            } catch (Exception ignored) {
            }
            savePatch(this, patch, "App update settings saved", onSaved,
                    () -> { saving = true; },
                    () -> { if (!destroyed) saving = false; },
                    () -> { if (!destroyed) saving = false; });
        }

        @Override public void onFragmentDestroy() { destroyed = true; super.onFragmentDestroy(); }
    }

    // =========================================================================
    // Sub-Screen 4 — AI Test Factory
    // =========================================================================
    public static final class AiFactorySubFragment extends BaseFragment {
        private static final int ID_PRIMARY_MODE = 401;
        private static final int ID_MODEL_INPUT = 410;
        private static final int ID_TIMEOUT_PICKER = 411;
        private static final int ID_PROVIDER_BASE = 420;
        private static final int ID_TEST_ALL = 450;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private LinearLayout modelCard;
        private EditTextBoldCursor modelInput;

        private String aiProvider;
        private String aiModel;
        private final Map<String, Boolean> enabledProviders = new LinkedHashMap<>();
        private final List<String> failoverOrder = new ArrayList<>();
        private int timeoutMs;
        private boolean saving = false;
        private boolean testingAll = false;
        private String testingProvider = "";
        private final Map<String, String> lastTestStatus = new LinkedHashMap<>();
        private boolean destroyed = false;

        public AiFactorySubFragment(EveAdminModels.AppConfigModel cfg, OnConfigSaved onSaved) {
            this.baseline = cfg != null ? cfg : new EveAdminModels.AppConfigModel(1, false, "", "draft");
            this.onSaved = onSaved;
            this.aiProvider = this.baseline.aiProvider;
            this.aiModel = this.baseline.aiModel;
            this.enabledProviders.putAll(this.baseline.aiEnabledProviders);
            this.failoverOrder.addAll(this.baseline.aiFailoverOrder);
            this.timeoutMs = this.baseline.aiTimeoutMs;
        }

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            destroyed = false;
            setHasOwnBackground(true);
            Theme.ResourcesProvider rp = getResourceProvider();

            modelInput = createInput(context, rp, modelPlaceholderForProvider(aiProvider),
                    aiModel, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            modelInput.setSingleLine(true);
            modelInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
            modelInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    aiModel = s != null ? s.toString().trim() : "";
                    updateSubtitle();
                }
            });
            modelCard = createLabeledInputCard(context, rp, "Model Override (Optional)", modelInput);

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "AI Test Factory", "", true, false,
                    this::fillItems, this::onClick,
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) {
                            if (id == -1) handleBack();
                            else if (id == MENU_SAVE) save();
                        }
                    }, null);
            listView = chrome.listView;
            if (simpleActionBar != null) {
                simpleActionBar.createMenu().addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
            }
            updateSubtitle();
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }

        private boolean isDirty() {
            return !aiProvider.equals(baseline.aiProvider)
                    || !aiModel.equals(baseline.aiModel)
                    || !enabledProviders.equals(baseline.aiEnabledProviders)
                    || !failoverOrder.equals(baseline.aiFailoverOrder)
                    || timeoutMs != baseline.aiTimeoutMs;
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            simpleActionBar.setSubtitle(isDirty()
                    ? "Unsaved changes"
                    : (providerDisplayName(aiProvider) + " • " + (timeoutMs / 1000) + "s timeout"));
        }

        @Override public boolean onBackPressed(boolean invoked) {
            if (invoked && isDirty()) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
                return false;
            }
            return super.onBackPressed(invoked);
        }

        private void handleBack() {
            if (isDirty()) EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            else finishFragment();
        }

        private String formatFailoverChainLabel() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < failoverOrder.size(); i++) {
                String p = failoverOrder.get(i);
                if (!Boolean.TRUE.equals(enabledProviders.get(p))) {
                    continue;
                }
                if (sb.length() > 0) sb.append(" -> ");
                sb.append(providerDisplayName(p));
            }
            return sb.length() > 0 ? sb.toString() : "No enabled providers";
        }

        private String buildProviderSummary(String provider, boolean enabled, boolean hasSecret) {
            if (lastTestStatus.containsKey(provider)) {
                return lastTestStatus.get(provider);
            }
            if (!enabled) {
                return hasSecret ? "Disabled" : "Disabled • Secret Missing";
            }
            return hasSecret ? "Ready • Enabled" : "Secret Missing";
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            items.add(UItem.asHeader("Routing & Timeout"));
            String modeSub = "auto".equals(aiProvider)
                    ? formatFailoverChainLabel()
                    : ("Pinned to " + providerDisplayName(aiProvider));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PRIMARY_MODE, IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.msg_bot, "Primary Strategy",
                    modeSub, providerDisplayName(aiProvider)));
            items.add(UItem.asCustom(ID_MODEL_INPUT, modelCard));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TIMEOUT_PICKER, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_recent, "Per-Provider Timeout",
                    "Request limit before failover", (timeoutMs / 1000) + "s"));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Providers & Failover Order"));
            for (int i = 0; i < failoverOrder.size(); i++) {
                String p = failoverOrder.get(i);
                boolean en = Boolean.TRUE.equals(enabledProviders.get(p));
                boolean hasSecret = baseline.hasConfiguredSecret(p);
                int topColor;
                int bottomColor;
                if (!en) {
                    topColor = IconBackgroundColors.GRAY.top;
                    bottomColor = IconBackgroundColors.GRAY.bottom;
                } else if (!hasSecret) {
                    topColor = IconBackgroundColors.ORANGE.top;
                    bottomColor = IconBackgroundColors.ORANGE.bottom;
                } else if (i == 0) {
                    topColor = IconBackgroundColors.GREEN.top;
                    bottomColor = IconBackgroundColors.GREEN.bottom;
                } else {
                    topColor = IconBackgroundColors.CYAN.top;
                    bottomColor = IconBackgroundColors.CYAN.bottom;
                }
                String badge;
                if (p.equals(testingProvider)) {
                    badge = "Pinging...";
                } else if (!en) {
                    badge = "Off";
                } else if (p.equals(aiProvider)) {
                    badge = "Pinned";
                } else if (i == 0 && "auto".equals(aiProvider)) {
                    badge = "Primary";
                } else {
                    badge = "Ready";
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_PROVIDER_BASE + i,
                        topColor, bottomColor,
                        R.drawable.msg_settings,
                        "#" + (i + 1) + " " + providerDisplayName(p),
                        buildProviderSummary(p, en, hasSecret),
                        badge));
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TEST_ALL,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_retry,
                    "Test All Active Providers",
                    "Ping enabled providers with configured secrets",
                    testingAll ? "Testing..." : "Run"));
            items.add(UItem.asShadow("Tap any provider card to enable/disable, reorder, or run a live ping test."));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            if (item.id == ID_PRIMARY_MODE) {
                showPrimaryModeSheet();
            } else if (item.id == ID_TIMEOUT_PICKER) {
                showTimeoutPicker();
            } else if (item.id == ID_TEST_ALL) {
                testAllActiveProviders();
            } else if (item.id >= ID_PROVIDER_BASE && item.id < ID_PROVIDER_BASE + failoverOrder.size()) {
                int idx = item.id - ID_PROVIDER_BASE;
                showProviderActionsSheet(idx);
            }
        }

        private void showPrimaryModeSheet() {
            Activity act = getParentActivity();
            if (act == null) return;
            Theme.ResourcesProvider rp = getResourceProvider();
            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(0, dp(6), 0, dp(12));

            TextView titleTv = new TextView(act);
            titleTv.setText("Primary AI Mode");
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            titleTv.setPadding(dp(22), dp(12), dp(22), dp(8));
            root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            final String[] keys = new String[] { "auto", "openrouter", "groq", "openai", "gemini" };
            final String[] subs = new String[] {
                    "Follow enabled failover order automatically",
                    "Route directly to OpenRouter first",
                    "Route directly to Groq first",
                    "Route directly to OpenAI first",
                    "Route directly to Gemini first"
            };
            BottomSheet[] holder = new BottomSheet[1];
            for (int i = 0; i < keys.length; i++) {
                final String key = keys[i];
                RadioButtonCell cell = new RadioButtonCell(act, true);
                cell.setBackground(Theme.getSelectorDrawable(false));
                cell.setTextAndValue(providerDisplayName(key), subs[i], false, key.equals(aiProvider));
                cell.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    selectProvider(key);
                });
                root.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
            BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
            builder.setCustomView(root);
            BottomSheet sheet = builder.create();
            holder[0] = sheet;
            showDialog(sheet);
        }

        private void showProviderActionsSheet(int idx) {
            Activity act = getParentActivity();
            if (act == null || idx < 0 || idx >= failoverOrder.size()) return;
            Theme.ResourcesProvider rp = getResourceProvider();
            String provider = failoverOrder.get(idx);
            boolean enabled = Boolean.TRUE.equals(enabledProviders.get(provider));
            boolean hasSecret = baseline.hasConfiguredSecret(provider);

            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(0, dp(6), 0, dp(12));

            TextView titleTv = new TextView(act);
            titleTv.setText("#" + (idx + 1) + " " + providerDisplayName(provider));
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            titleTv.setPadding(dp(22), dp(12), dp(22), dp(2));
            root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            String detailText = (enabled ? "Enabled" : "Disabled")
                    + " • " + (hasSecret ? "Worker secret configured" : "Worker secret missing")
                    + (lastTestStatus.containsKey(provider) ? ("\nLast ping: " + lastTestStatus.get(provider)) : "");
            TextView detailTv = new TextView(act);
            detailTv.setText(detailText);
            detailTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            detailTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
            detailTv.setPadding(dp(22), 0, dp(22), dp(10));
            root.addView(detailTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            BottomSheet[] holder = new BottomSheet[1];

            TextCheckCell enableCell = new TextCheckCell(act, rp);
            enableCell.setBackground(Theme.getSelectorDrawable(false));
            enableCell.setTextAndCheck("Enable " + providerDisplayName(provider), enabled, false);
            enableCell.setOnClickListener(v -> {
                boolean wasEnabled = Boolean.TRUE.equals(enabledProviders.get(provider));
                if (toggleProviderEnabled(provider)) {
                    enableCell.setChecked(!wasEnabled);
                    if (holder[0] != null) holder[0].dismiss();
                }
            });
            root.addView(enableCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addSheetActionRow(root, act, rp, R.drawable.msg_retry, "Live Ping Test", () -> {
                if (holder[0] != null) holder[0].dismiss();
                testProviderConnection(provider);
            });
            if (idx > 0) {
                addSheetActionRow(root, act, rp, R.drawable.msg_go_up, "Move Up in Failover Order", () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    String moved = failoverOrder.remove(idx);
                    failoverOrder.add(idx - 1, moved);
                    refresh();
                });
                addSheetActionRow(root, act, rp, R.drawable.msg_pin, "Set as #1 Primary", () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    String moved = failoverOrder.remove(idx);
                    failoverOrder.add(0, moved);
                    refresh();
                });
            }
            if (!provider.equals(aiProvider)) {
                addSheetActionRow(root, act, rp, R.drawable.msg_bot, "Pin as Primary Strategy", () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    selectProvider(provider);
                });
            }

            BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
            builder.setCustomView(root);
            BottomSheet sheet = builder.create();
            holder[0] = sheet;
            showDialog(sheet);
        }

        private void addSheetActionRow(
                LinearLayout root, Context context, Theme.ResourcesProvider rp,
                int iconRes, String label, Runnable onTap) {
            BottomSheet.BottomSheetCell cell = new BottomSheet.BottomSheetCell(context, 0, rp);
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setTextAndIcon(label, iconRes);
            cell.setOnClickListener(v -> onTap.run());
            root.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }

        private boolean toggleProviderEnabled(String provider) {
            boolean next = !Boolean.TRUE.equals(enabledProviders.get(provider));
            if (!next) {
                int enabledCount = 0;
                for (Boolean b : enabledProviders.values()) {
                    if (Boolean.TRUE.equals(b)) enabledCount++;
                }
                if (enabledCount <= 1) {
                    BulletinFactory.of(this).createErrorBulletin("At least one AI provider must remain enabled.").show();
                    return false;
                }
            }
            enabledProviders.put(provider, next);
            refresh();
            return true;
        }

        private void testAllActiveProviders() {
            if (testingAll || !TextUtils.isEmpty(testingProvider)) return;
            List<String> queue = new ArrayList<>();
            for (String p : failoverOrder) {
                if (Boolean.TRUE.equals(enabledProviders.get(p)) && baseline.hasConfiguredSecret(p)) {
                    queue.add(p);
                }
            }
            if (queue.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin("No enabled providers have configured Worker secrets.").show();
                return;
            }
            testingAll = true;
            pingProviderQueue(queue, 0, 0, 0);
        }

        private void pingProviderQueue(List<String> queue, int index, int passed, int failed) {
            if (destroyed) return;
            if (index >= queue.size()) {
                testingAll = false;
                testingProvider = "";
                refresh();
                String msg = "Tested " + queue.size() + " providers: " + passed + " passed"
                        + (failed > 0 ? (", " + failed + " failed") : "");
                if (failed == 0) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, msg).show();
                } else {
                    BulletinFactory.of(this).createErrorBulletin(msg).show();
                }
                return;
            }
            String provider = queue.get(index);
            testingProvider = provider;
            refresh();
            String overrideModel = provider.equals(aiProvider) && !TextUtils.isEmpty(aiModel) ? aiModel : null;
            EveAdminRepository repo = EveAdminRepository.getInstance();
            EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
                @Override public void onSuccess(JSONObject data) {
                    if (destroyed) return;
                    boolean ok = data != null && data.optBoolean("reachable", false);
                    String modelUsed = data != null ? data.optString("model", "") : "";
                    long latency = data != null ? data.optLong("latencyMs", 0L) : 0L;
                    String detail = data != null ? data.optString("detail", "") : "";
                    String summary = ok
                            ? ("Pass • " + latency + "ms" + (!modelUsed.isEmpty() ? (" • " + modelUsed) : ""))
                            : ("Fail • " + (!detail.isEmpty() ? detail : "Probe failed"));
                    lastTestStatus.put(provider, summary);
                    pingProviderQueue(queue, index + 1, passed + (ok ? 1 : 0), failed + (ok ? 0 : 1));
                }

                @Override public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    String err = !TextUtils.isEmpty(message) ? message : "Probe failed";
                    lastTestStatus.put(provider, "Fail • " + err);
                    pingProviderQueue(queue, index + 1, passed, failed + 1);
                }
            };
            repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.checkAiHealth(token, provider, overrideModel)));
        }

        private void selectProvider(String next) {
            aiProvider = next;
            if (modelInput != null) {
                modelInput.setHint(modelPlaceholderForProvider(aiProvider));
            }
            refresh();
        }

        private void showTimeoutPicker() {
            Activity act = getParentActivity();
            if (act == null) return;
            final int[] optionsMs = new int[]{10000, 15000, 20000, 30000, 45000, 60000, 90000};
            final CharSequence[] labels = new CharSequence[]{"10 seconds", "15 seconds", "20 seconds", "30 seconds (Default)", "45 seconds", "60 seconds", "90 seconds"};
            EveAdminDialogUi.showIconActionSheet(
                    this,
                    "Provider Request Timeout",
                    labels,
                    EveAdminDialogUi.uniformIcons(labels.length, R.drawable.msg_recent),
                    which -> {
                        if (which >= 0 && which < optionsMs.length) {
                            timeoutMs = optionsMs[which];
                            refresh();
                        }
                    });
        }

        private void testProviderConnection(String provider) {
            if (!TextUtils.isEmpty(testingProvider)) return;
            testingProvider = provider;
            refresh();
            String overrideModel = provider.equals(aiProvider) && !TextUtils.isEmpty(aiModel) ? aiModel : null;
            EveAdminRepository repo = EveAdminRepository.getInstance();
            EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
                @Override public void onSuccess(JSONObject data) {
                    if (destroyed) return;
                    testingProvider = "";
                    boolean ok = data != null && data.optBoolean("reachable", false);
                    String modelUsed = data != null ? data.optString("model", "") : "";
                    long latency = data != null ? data.optLong("latencyMs", 0L) : 0L;
                    String detail = data != null ? data.optString("detail", "") : "";
                    String summary = ok
                            ? ("Reachable • " + modelUsed + " • " + latency + "ms")
                            : (!detail.isEmpty() ? detail : "Provider probe failed");
                    lastTestStatus.put(provider, summary);
                    refresh();
                    if (ok) {
                        BulletinFactory.of(AiFactorySubFragment.this).createSimpleBulletin(
                                R.raw.contact_check, providerDisplayName(provider) + ": OK (" + latency + "ms)").show();
                    } else {
                        BulletinFactory.of(AiFactorySubFragment.this).createErrorBulletin(
                                providerDisplayName(provider) + ": " + summary).show();
                    }
                }

                @Override public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    testingProvider = "";
                    String err = !TextUtils.isEmpty(message) ? message : "Probe failed";
                    lastTestStatus.put(provider, err);
                    refresh();
                    BulletinFactory.of(AiFactorySubFragment.this).createErrorBulletin(err).show();
                }
            };
            repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.checkAiHealth(token, provider, overrideModel)));
        }

        private void refresh() {
            updateSubtitle();
            if (listView != null && listView.adapter != null) listView.adapter.update(true);
        }

        private void save() {
            if (saving) return;
            if (!aiModel.isEmpty() && (aiModel.length() > 160 || aiModel.matches(".*\\s.*"))) {
                BulletinFactory.of(this).createErrorBulletin("Model ID cannot contain spaces or exceed 160 characters.").show();
                return;
            }
            if ("openrouter".equals(aiProvider) && !aiModel.isEmpty() && !aiModel.contains("/")) {
                BulletinFactory.of(this).createErrorBulletin("OpenRouter model IDs must use vendor/model format (e.g. openrouter/free).").show();
                return;
            }
            if ("gemini".equals(aiProvider) && !aiModel.isEmpty() && !aiModel.toLowerCase(Locale.US).startsWith("gemini-")) {
                BulletinFactory.of(this).createErrorBulletin("Gemini model IDs must start with 'gemini-'.").show();
                return;
            }
            JSONObject patch = new JSONObject();
            try {
                patch.put("aiProvider", aiProvider);
                patch.put("aiModel", aiModel);
                JSONObject enObj = new JSONObject();
                for (Map.Entry<String, Boolean> e : enabledProviders.entrySet()) {
                    enObj.put(e.getKey(), Boolean.TRUE.equals(e.getValue()));
                }
                patch.put("aiEnabledProviders", enObj);
                JSONArray orderArr = new JSONArray();
                for (String p : failoverOrder) orderArr.put(p);
                patch.put("aiFailoverOrder", orderArr);
                patch.put("aiTimeoutMs", timeoutMs);
            } catch (Exception ignored) {
            }
            savePatch(this, patch, "AI Test Factory settings saved", onSaved,
                    () -> { saving = true; },
                    () -> { if (!destroyed) saving = false; },
                    () -> { if (!destroyed) saving = false; });
        }

        @Override public void onFragmentDestroy() { destroyed = true; super.onFragmentDestroy(); }
    }

    // =========================================================================
    // Sub-Screen 5 — Telegram Links
    // =========================================================================
    public static final class TelegramLinksSubFragment extends BaseFragment {
        private static final int ID_SUPPORT = 502;
        private static final int ID_VERIFY_LINK = 503;
        private static final int ID_COPY_LINK = 504;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private EditTextBoldCursor supportInput;
        private TextView linkPreviewView;
        private LinearLayout supportCard;
        private String lastVerifyLabel = "";
        private boolean saving = false;
        private boolean destroyed = false;

        public TelegramLinksSubFragment(EveAdminModels.AppConfigModel cfg, OnConfigSaved onSaved) {
            this.baseline = cfg != null ? cfg : new EveAdminModels.AppConfigModel(1, false, "", "draft");
            this.onSaved = onSaved;
        }

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            destroyed = false;
            setHasOwnBackground(true);
            Theme.ResourcesProvider rp = getResourceProvider();

            String initialSupport = normalizeTelegramUsername(baseline.officialTelegramSupportUsername);
            supportInput = createInput(context, rp, "@username (5-32 chars)",
                    !initialSupport.isEmpty() ? ("@" + initialSupport) : "",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            supportInput.setSingleLine(true);

            supportCard = createLabeledInputCard(context, rp, "Official Support Username", supportInput);
            linkPreviewView = new TextView(context);
            linkPreviewView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            linkPreviewView.setPadding(0, dp(6), 0, 0);
            supportCard.addView(linkPreviewView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            supportInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    updateSubtitle();
                    updateLinkPreview();
                    String nextLabel = computeVerifyRowTitle();
                    if (!nextLabel.equals(lastVerifyLabel) && listView != null && listView.adapter != null) {
                        listView.adapter.update(true);
                    }
                }
            });

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "Telegram Links", "", true, false,
                    this::fillItems, this::onClick,
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) {
                            if (id == -1) handleBack();
                            else if (id == MENU_SAVE) save();
                        }
                    }, null);
            listView = chrome.listView;
            if (simpleActionBar != null) {
                simpleActionBar.createMenu().addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
            }
            updateSubtitle();
            updateLinkPreview();
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }

        private String normSupport() {
            return normalizeTelegramUsername(supportInput != null && supportInput.getText() != null ? supportInput.getText().toString() : "");
        }

        private boolean isDirty() {
            return !normSupport().equals(normalizeTelegramUsername(baseline.officialTelegramSupportUsername));
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            String sup = normSupport();
            if (isDirty()) {
                simpleActionBar.setSubtitle("Unsaved changes");
            } else {
                simpleActionBar.setSubtitle(!sup.isEmpty() ? ("@" + sup) : "Help & Support username");
            }
        }

        private void updateLinkPreview() {
            if (linkPreviewView == null) return;
            Theme.ResourcesProvider rp = getResourceProvider();
            String sup = normSupport();
            if (sup.isEmpty()) {
                linkPreviewView.setText("Not set — Help & Support link hidden from students");
                linkPreviewView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            } else if (!isValidTelegramUsernameOrEmpty(sup)) {
                linkPreviewView.setText("Username must be 5-32 chars (letters, digits, _) starting with a letter");
                linkPreviewView.setTextColor(Theme.getColor(Theme.key_text_RedBold, rp));
            } else {
                linkPreviewView.setText("Resolved link: https://t.me/" + sup);
                linkPreviewView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            }
        }

        @Override public boolean onBackPressed(boolean invoked) {
            if (invoked && isDirty()) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
                return false;
            }
            return super.onBackPressed(invoked);
        }

        private void handleBack() {
            if (isDirty()) EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            else finishFragment();
        }

        private String computeVerifyRowTitle() {
            String sup = normSupport();
            if (!sup.isEmpty() && isValidTelegramUsernameOrEmpty(sup)) {
                return "Open @" + sup + " in Telegram";
            }
            return "Open in Telegram";
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            items.add(UItem.asHeader("Official Support Handle"));
            items.add(UItem.asCustom(ID_SUPPORT, supportCard));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Verify & Share"));
            lastVerifyLabel = computeVerifyRowTitle();
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_VERIFY_LINK,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_openin,
                    lastVerifyLabel,
                    "Verify destination account or channel in Telegram",
                    "Open"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_COPY_LINK,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_copy,
                    "Copy Support Link",
                    "Copy formatted https://t.me/ URL to clipboard",
                    "Copy"));
            items.add(UItem.asShadow("Students see this handle in Help & Support and login assistance."));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            String sup = normSupport();
            if (item.id == ID_VERIFY_LINK) {
                if (sup.isEmpty() || !isValidTelegramUsernameOrEmpty(sup)) {
                    BulletinFactory.of(this).createErrorBulletin("Enter a valid Telegram username first.").show();
                    return;
                }
                Activity act = getParentActivity();
                if (act != null) {
                    Browser.openUrl(act, "https://t.me/" + sup);
                }
            } else if (item.id == ID_COPY_LINK) {
                if (sup.isEmpty() || !isValidTelegramUsernameOrEmpty(sup)) {
                    BulletinFactory.of(this).createErrorBulletin("Enter a valid Telegram username first.").show();
                    return;
                }
                if (AndroidUtilities.addToClipboard("https://t.me/" + sup)) {
                    BulletinFactory.of(this).createCopyBulletin("Copied https://t.me/" + sup).show();
                }
            }
        }

        private void save() {
            if (saving) return;
            if (supportInput != null) {
                supportInput.clearFocus();
            }
            AndroidUtilities.hideKeyboard(fragmentView);
            String sup = normSupport();
            if (!isValidTelegramUsernameOrEmpty(sup)) {
                BulletinFactory.of(this).createErrorBulletin("Support username must be 5-32 chars (letters, digits, underscore) starting with a letter.").show();
                return;
            }
            JSONObject patch = new JSONObject();
            try {
                patch.put("officialTelegramSupportUsername", sup.isEmpty() ? "" : ("@" + sup));
            } catch (Exception ignored) {
            }
            savePatch(this, patch, sup.isEmpty() ? "Support link cleared" : ("Support link saved: @" + sup), onSaved,
                    () -> { saving = true; },
                    () -> { if (!destroyed) saving = false; },
                    () -> { if (!destroyed) saving = false; });
        }

        @Override public void onFragmentDestroy() { destroyed = true; super.onFragmentDestroy(); }
    }

    // =========================================================================
    // Sub-Screen 6 — About Hub (launches EveAdminContentEditorFragment)
    // =========================================================================
    public static final class LegalCopyHubSubFragment extends BaseFragment {
        private static final int ID_ABOUT = 601;
        private static final int ID_PRIVACY = 602;
        private static final int ID_TERMS = 603;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;

        @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
        @Override protected boolean useSimpleActionBar() { return true; }
        @Override protected boolean useFadeDrawableForActionBar() { return false; }
        @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
        @Override public boolean isSupportEdgeToEdge() { return true; }
        @Override public boolean drawEdgeNavigationBar() { return false; }

        @Override
        public View createView(Context context) {
            setHasOwnBackground(true);
            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                    "About", "About EVE & legal pages", true, false,
                    this::fillItems, this::onClick,
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override public void onItemClick(int id) {
                            if (id == -1) finishFragment();
                        }
                    }, null);
            listView = chrome.listView;
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            items.add(UItem.asHeader("About & Legal Pages"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_ABOUT, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_info, "About EVE",
                    "App overview & mission (/legal/about)", "Edit"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PRIVACY, IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.settings_privacy, "Privacy Policy",
                    "Student data & privacy (/legal/privacy)", "Edit"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TERMS, IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_log, "Terms of Service",
                    "Usage rules & terms (/legal/terms)", "Edit"));
            items.add(UItem.asShadow("Updates apply immediately to the live hosted pages in the app."));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (item.id == ID_ABOUT) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_ABOUT, "About EVE"));
            } else if (item.id == ID_PRIVACY) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_PRIVACY, "Privacy Policy"));
            } else if (item.id == ID_TERMS) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_TERMS, "Terms of Service"));
            }
        }
    }
}
