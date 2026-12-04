package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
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
        while (cleaned.startsWith("@")) {
            cleaned = cleaned.substring(1).trim();
        }
        return cleaned;
    }

    public static boolean isValidTelegramUsernameOrEmpty(@Nullable String normalized) {
        return normalized == null || normalized.isEmpty() || TELEGRAM_USERNAME_REGEX.matcher(normalized).matches();
    }

    public static String formatUpdatedFooter(@Nullable EveAdminModels.AppConfigModel cfg, String fallback) {
        if (cfg != null && cfg.updatedAt > 0L) {
            String by = !TextUtils.isEmpty(cfg.updatedBy) ? cfg.updatedBy : "Admin";
            return "Last updated by " + by + " at " + EveAdminUiChrome.formatDateTime(cfg.updatedAt) + "\n\n" + fallback;
        }
        return fallback;
    }

    private static LinearLayout createInputCard(Context context, Theme.ResourcesProvider rp, EditTextBoldCursor input) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(12), dp(18), dp(12));
        card.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return card;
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

    private static String providerDisplayName(String key) {
        if ("openrouter".equals(key)) return "OpenRouter";
        if ("groq".equals(key)) return "Groq";
        if ("openai".equals(key)) return "OpenAI";
        if ("gemini".equals(key)) return "Gemini";
        return "Auto Failover";
    }

    private static String modelPlaceholderForProvider(String provider) {
        if ("openrouter".equals(provider)) return "openrouter/free or <vendor>/<model>:free";
        if ("groq".equals(provider)) return "openai/gpt-oss-120b or llama-3.3-70b-versatile";
        if ("openai".equals(provider)) return "gpt-4o-mini or gpt-4.1-mini";
        if ("gemini".equals(provider)) return "gemini-3.5-flash-lite";
        return "Leave empty to use default chain (or specify a model)";
    }

    // =========================================================================
    // Sub-Screen 1 — Maintenance
    // =========================================================================
    public static final class MaintenanceSubFragment extends BaseFragment {
        private static final int ID_TOGGLE = 101;
        private static final int ID_MSG = 102;
        private static final int ID_ETA = 103;
        private static final int ID_START = 104;
        private static final int ID_END = 105;
        private static final int ID_CLEAR_SCHED = 106;
        private static final int ID_BANNER_INFO = 107;
        private static final int ID_BANNER_WARN = 108;
        private static final int ID_BYPASS = 109;
        private static final int ID_VISUAL = 110;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private EveTelegramAvatarPicker visualPicker;
        private LinearLayout msgCard;
        private EditTextBoldCursor msgInput;
        private TextView msgCounter;
        private LinearLayout etaCard;
        private EditTextBoldCursor etaInput;

        private boolean maintenanceMode;
        private String maintenanceMessage;
        private String maintenanceEta;
        private long maintenanceStartAt;
        private long maintenanceEndAt;
        private String bannerType;
        private boolean adminBypass;
        private String maintenanceAvatarUrl;
        private String maintenanceAvatarEmoji;
        private boolean saving = false;
        private boolean destroyed = false;

        public MaintenanceSubFragment(EveAdminModels.AppConfigModel cfg, OnConfigSaved onSaved) {
            this.baseline = cfg != null ? cfg : new EveAdminModels.AppConfigModel(1, false, "", "draft");
            this.onSaved = onSaved;
            this.maintenanceMode = this.baseline.maintenanceMode;
            this.maintenanceMessage = this.baseline.maintenanceMessage;
            this.maintenanceEta = this.baseline.maintenanceEta;
            this.maintenanceStartAt = this.baseline.maintenanceStartAt;
            this.maintenanceEndAt = this.baseline.maintenanceEndAt;
            this.bannerType = this.baseline.maintenanceBannerType;
            this.adminBypass = this.baseline.maintenanceAdminBypass;
            this.maintenanceAvatarUrl = this.baseline.maintenanceAvatarUrl != null ? this.baseline.maintenanceAvatarUrl : "";
            this.maintenanceAvatarEmoji = this.baseline.maintenanceAvatarEmoji != null ? this.baseline.maintenanceAvatarEmoji : "";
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
            msgCard.addView(msgCounter, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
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

            etaInput = createInput(context, rp, "Optional ETA (e.g. Back by 8:30 PM IST)",
                    maintenanceEta, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            etaInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(80)});
            etaInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    maintenanceEta = s != null ? s.toString().trim() : "";
                    updateSubtitle();
                }
            });
            etaCard = createInputCard(context, rp, etaInput);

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
                    uploadMaintenanceVisual(fallbackPngBytes, mimeType, descriptor);
                }

                @Override
                public void onAnimatedStickerAvatarCaptured(
                        long stickersetId, long stickersetAccessHash, long stickerId,
                        int[] backgroundColors, byte[] fallbackPngBytes, String mimeType, @Nullable Bitmap previewBitmap) {
                    String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                            stickersetId, stickersetAccessHash, stickerId, backgroundColors);
                    uploadMaintenanceVisual(fallbackPngBytes, mimeType, descriptor);
                }

                @Override
                public void onAvatarRemoved() {
                    removeMaintenanceVisual();
                }
            });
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
                    || adminBypass != baseline.maintenanceAdminBypass;
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            simpleActionBar.setSubtitle(isDirty() ? "Unsaved changes" : (maintenanceMode ? "Currently under maintenance" : "Currently online"));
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

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            items.add(UItem.asHeader("Maintenance Status"));
            items.add(UItem.asCheck(ID_TOGGLE, "Enable Maintenance Mode").setChecked(maintenanceMode));
            items.add(UItem.asShadow("When enabled, students see a full-screen notice and cannot sign in, sync profile data, load tests, or submit/save mock-test attempts."));

            items.add(UItem.asHeader("Student Notice (Max 200 chars)"));
            items.add(UItem.asCustom(ID_MSG, msgCard));
            items.add(UItem.asShadow("Write a clear message for students explaining the maintenance window."));

            items.add(UItem.asHeader("Optional ETA & Banner Style"));
            items.add(UItem.asCustom(ID_ETA, etaCard));
            items.add(UItem.asRadio(ID_BANNER_INFO, "Info Style (Blue)").setChecked("info".equals(bannerType)));
            items.add(UItem.asRadio(ID_BANNER_WARN, "Warning Style (Red/Alert)").setChecked("warning".equals(bannerType)));
            items.add(UItem.asShadow("Optional ETA appears cleanly under the student maintenance message."));

            items.add(UItem.asHeader("Optional Scheduled Window"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_START, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom, R.drawable.msg_calendar2,
                    "Scheduled Start", maintenanceStartAt > 0L ? EveAdminUiChrome.formatDateTime(maintenanceStartAt) : "Not scheduled",
                    maintenanceStartAt > 0L ? "Change" : "Set"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_END, IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom, R.drawable.msg_calendar2,
                    "Scheduled End", maintenanceEndAt > 0L ? EveAdminUiChrome.formatDateTime(maintenanceEndAt) : "Not scheduled",
                    maintenanceEndAt > 0L ? "Change" : "Set"));
            if (maintenanceStartAt > 0L || maintenanceEndAt > 0L) {
                items.add(UItem.asButton(ID_CLEAR_SCHED, R.drawable.msg_delete, "Clear Scheduled Window").red());
            }
            items.add(UItem.asShadow("Leave unscheduled to control maintenance strictly via the toggle above."));

            items.add(UItem.asHeader("Maintenance Screen Visual"));
            boolean hasVisual = !TextUtils.isEmpty(maintenanceAvatarUrl) || !TextUtils.isEmpty(maintenanceAvatarEmoji);
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    ID_VISUAL,
                    "maintenance_visual",
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            "eve_maintenance_visual",
                            "Maintenance Visual",
                            hasVisual
                                    ? "Custom Photo, Animated Emoji, or Sticker • Tap to change or clear"
                                    : "Default Telegram duck animation • Tap to set Photo, Emoji, or Sticker",
                            maintenanceAvatarUrl,
                            maintenanceAvatarEmoji,
                            4,
                            hasVisual ? "Custom" : "Default",
                            hasVisual ? EveAdminUiChrome.AvatarRowCell.BADGE_BLUE : EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL)));
            items.add(UItem.asShadow("Displayed inside a 112dp circular frame on the student Maintenance Mode screen."));

            items.add(UItem.asHeader("Admin Access"));
            items.add(UItem.asCheck(ID_BYPASS, "Allow Admins to Bypass Maintenance").setChecked(adminBypass));
            items.add(UItem.asShadow(formatUpdatedFooter(baseline,
                    "When enabled, verified admins can still open and test the app normally during maintenance.")));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            if (item.id == ID_TOGGLE) {
                confirmToggleMaintenance();
            } else if (item.id == ID_BANNER_INFO) {
                bannerType = "info";
                refresh();
            } else if (item.id == ID_BANNER_WARN) {
                bannerType = "warning";
                refresh();
            } else if (item.id == ID_START) {
                pickDateTime(true);
            } else if (item.id == ID_END) {
                pickDateTime(false);
            } else if (item.id == ID_CLEAR_SCHED) {
                maintenanceStartAt = 0L;
                maintenanceEndAt = 0L;
                refresh();
            } else if (item.id == ID_VISUAL) {
                if (visualPicker != null) {
                    boolean hasVisual = !TextUtils.isEmpty(maintenanceAvatarUrl) || !TextUtils.isEmpty(maintenanceAvatarEmoji);
                    visualPicker.open(hasVisual);
                }
            } else if (item.id == ID_BYPASS) {
                adminBypass = !adminBypass;
                refresh();
            }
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

        private void pickDateTime(boolean isStart) {
            Activity act = getParentActivity();
            if (act == null) return;
            Calendar cal = Calendar.getInstance();
            long existing = isStart ? maintenanceStartAt : maintenanceEndAt;
            if (existing > 0L) cal.setTimeInMillis(existing);
            new DatePickerDialog(act, (dpView, y, m, d) -> {
                cal.set(Calendar.YEAR, y);
                cal.set(Calendar.MONTH, m);
                cal.set(Calendar.DAY_OF_MONTH, d);
                new TimePickerDialog(act, (tpView, hh, mm) -> {
                    cal.set(Calendar.HOUR_OF_DAY, hh);
                    cal.set(Calendar.MINUTE, mm);
                    cal.set(Calendar.SECOND, 0);
                    cal.set(Calendar.MILLISECOND, 0);
                    if (isStart) {
                        maintenanceStartAt = cal.getTimeInMillis();
                    } else {
                        maintenanceEndAt = cal.getTimeInMillis();
                    }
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
            if (maintenanceStartAt > 0L && maintenanceEndAt > 0L && maintenanceEndAt <= maintenanceStartAt) {
                BulletinFactory.of(this).createErrorBulletin("Scheduled end time must be after start time.").show();
                return;
            }
            JSONObject patch = new JSONObject();
            try {
                patch.put("maintenance_mode", maintenanceMode);
                patch.put("maintenance_message", msg);
                patch.put("maintenance_eta", maintenanceEta != null ? maintenanceEta.trim() : "");
                patch.put("maintenance_start_at", maintenanceStartAt);
                patch.put("maintenance_end_at", maintenanceEndAt);
                patch.put("maintenance_banner_type", bannerType);
                patch.put("maintenance_admin_bypass", adminBypass);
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
        private static final int ID_LATEST = 202;
        private static final int ID_MIN = 203;
        private static final int ID_URL = 204;
        private static final int ID_MSG = 205;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private EditTextBoldCursor latestInput;
        private EditTextBoldCursor minInput;
        private EditTextBoldCursor urlInput;
        private EditTextBoldCursor msgInput;
        private LinearLayout latestCard;
        private LinearLayout minCard;
        private LinearLayout urlCard;
        private LinearLayout msgCard;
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

            latestInput = createInput(context, rp, "Latest Version Code (e.g. 60)",
                    String.valueOf(baseline.latestVersionCode), InputType.TYPE_CLASS_NUMBER);
            minInput = createInput(context, rp, "Minimum Supported Version Code (e.g. 55)",
                    String.valueOf(baseline.minSupportedVersionCode), InputType.TYPE_CLASS_NUMBER);
            urlInput = createInput(context, rp, "https://play.google.com/store/apps/details?id=com.eve.app",
                    baseline.updateUrl, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            msgInput = createInput(context, rp, "Release notes / update message...",
                    baseline.updateMessage, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            msgInput.setSingleLine(false);
            msgInput.setMinLines(3);
            msgInput.setGravity(Gravity.TOP | Gravity.START);
            msgInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(300)});

            TextWatcher dirtyWatcher = new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { updateSubtitle(); }
            };
            latestInput.addTextChangedListener(dirtyWatcher);
            minInput.addTextChangedListener(dirtyWatcher);
            urlInput.addTextChangedListener(dirtyWatcher);
            msgInput.addTextChangedListener(dirtyWatcher);

            latestCard = createInputCard(context, rp, latestInput);
            minCard = createInputCard(context, rp, minInput);
            urlCard = createInputCard(context, rp, urlInput);
            msgCard = createInputCard(context, rp, msgInput);

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "App Updates", "", true, true,
                    this::fillItems, null,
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

        private String textOf(EditTextBoldCursor et) {
            return et != null && et.getText() != null ? et.getText().toString().trim() : "";
        }

        private boolean isDirty() {
            return !textOf(latestInput).equals(String.valueOf(baseline.latestVersionCode))
                    || !textOf(minInput).equals(String.valueOf(baseline.minSupportedVersionCode))
                    || !textOf(urlInput).equals(baseline.updateUrl)
                    || !textOf(msgInput).equals(baseline.updateMessage);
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
            items.add(UItem.asHeader("Installed Build"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_INSTALLED, IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_info, "Current Installed versionCode",
                    "Read-only build version running on this device", "v" + installed));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Latest Version Code (Soft Update)"));
            items.add(UItem.asCustom(ID_LATEST, latestCard));
            items.add(UItem.asShadow("Students below this version receive a dismissible update prompt."));

            items.add(UItem.asHeader("Minimum Supported Version Code (Force Update)"));
            items.add(UItem.asCustom(ID_MIN, minCard));
            items.add(UItem.asShadow("Must be less than or equal to Latest Version Code. Students below Minimum cannot bypass the update prompt."));

            items.add(UItem.asHeader("Update Link (https://)"));
            items.add(UItem.asCustom(ID_URL, urlCard));
            items.add(UItem.asShadow("Play Store or official HTTPS download page opened when students tap Update Now."));

            items.add(UItem.asHeader("Update Message"));
            items.add(UItem.asCustom(ID_MSG, msgCard));
            items.add(UItem.asShadow(formatUpdatedFooter(baseline, "Optional short note shown in the student update dialog.")));
        }

        private void save() {
            if (saving) return;
            int latestVer;
            int minVer;
            try {
                latestVer = Integer.parseInt(textOf(latestInput));
                minVer = Integer.parseInt(textOf(minInput));
            } catch (NumberFormatException e) {
                BulletinFactory.of(this).createErrorBulletin("Enter valid integer version codes (1 or higher).").show();
                return;
            }
            if (minVer < 1 || latestVer < 1) {
                BulletinFactory.of(this).createErrorBulletin("Version codes must be 1 or higher.").show();
                return;
            }
            if (minVer > latestVer) {
                BulletinFactory.of(this).createErrorBulletin("Minimum supported versionCode cannot exceed latest versionCode.").show();
                return;
            }
            String url = textOf(urlInput);
            if (!url.isEmpty() && !url.startsWith("https://")) {
                BulletinFactory.of(this).createErrorBulletin("Update URL must start with https:// (or leave empty).").show();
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
    // Sub-Screen 3 — Exam Publishing
    // =========================================================================
    public static final class ExamPublishingSubFragment extends BaseFragment {
        private static final int ID_DRAFT = 301;
        private static final int ID_LIVE = 302;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;
        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private String publishMode;
        private boolean saving = false;
        private boolean destroyed = false;

        public ExamPublishingSubFragment(EveAdminModels.AppConfigModel cfg, OnConfigSaved onSaved) {
            this.baseline = cfg != null ? cfg : new EveAdminModels.AppConfigModel(1, false, "", "draft");
            this.onSaved = onSaved;
            this.publishMode = "live".equalsIgnoreCase(this.baseline.defaultPublishMode) ? "live" : "draft";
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
            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "Exam Publishing", "", true, true,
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
            String baseMode = "live".equalsIgnoreCase(baseline.defaultPublishMode) ? "live" : "draft";
            return !publishMode.equals(baseMode);
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            simpleActionBar.setSubtitle(isDirty() ? "Unsaved changes" : ("Global default: " + ("live".equals(publishMode) ? "Live" : "Draft")));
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
            items.add(UItem.asHeader("Global Default Publish Mode"));
            items.add(UItem.asRadio(ID_DRAFT, "Draft (Recommended — hidden until reviewed)").setChecked("draft".equals(publishMode)));
            items.add(UItem.asRadio(ID_LIVE, "Live (Visible to students immediately)").setChecked("live".equals(publishMode)));
            items.add(UItem.asShadow(formatUpdatedFooter(baseline,
                    "Applies to exams using 'Inherit' publish mode. 'Paused' is configured per individual exam inside Exams Management.")));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            if (item.id == ID_DRAFT) {
                publishMode = "draft";
            } else if (item.id == ID_LIVE) {
                publishMode = "live";
            }
            updateSubtitle();
            if (listView != null && listView.adapter != null) listView.adapter.update(true);
        }

        private void save() {
            if (saving) return;
            JSONObject patch = new JSONObject();
            try {
                patch.put("default_publish_mode", publishMode);
            } catch (Exception ignored) {
            }
            savePatch(this, patch, "Exam publishing default saved", onSaved,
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
        private static final int ID_STRAT_AUTO = 401;
        private static final int ID_STRAT_OPENROUTER = 402;
        private static final int ID_STRAT_GROQ = 403;
        private static final int ID_STRAT_OPENAI = 404;
        private static final int ID_STRAT_GEMINI = 405;
        private static final int ID_MODEL_INPUT = 410;
        private static final int ID_TIMEOUT_PICKER = 411;
        private static final int ID_TOGGLE_BASE = 420;
        private static final int ID_MOVE_BASE = 430;
        private static final int ID_TEST_BASE = 440;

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
            modelInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
            modelInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    aiModel = s != null ? s.toString().trim() : "";
                    updateSubtitle();
                }
            });
            modelCard = createInputCard(context, rp, modelInput);

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "AI Test Factory", "", true, true,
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
                boolean en = Boolean.TRUE.equals(enabledProviders.get(p));
                if (sb.length() > 0) sb.append(" -> ");
                sb.append(providerDisplayName(p));
                if (!en) sb.append(" (off)");
            }
            return sb.toString();
        }

        private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            EveAdminUiChrome.addTopSpace(items);
            items.add(UItem.asHeader("Primary Provider Strategy"));
            items.add(UItem.asRadio(ID_STRAT_AUTO, "Auto Failover").setChecked("auto".equals(aiProvider)));
            items.add(UItem.asRadio(ID_STRAT_OPENROUTER, "OpenRouter").setChecked("openrouter".equals(aiProvider)));
            items.add(UItem.asRadio(ID_STRAT_GROQ, "Groq").setChecked("groq".equals(aiProvider)));
            items.add(UItem.asRadio(ID_STRAT_OPENAI, "OpenAI").setChecked("openai".equals(aiProvider)));
            items.add(UItem.asRadio(ID_STRAT_GEMINI, "Gemini").setChecked("gemini".equals(aiProvider)));
            items.add(UItem.asShadow("Failover chain:\n" + formatFailoverChainLabel()));

            items.add(UItem.asHeader("Optional Model Override"));
            items.add(UItem.asCustom(ID_MODEL_INPUT, modelCard));
            items.add(UItem.asShadow("Expected format: " + modelPlaceholderForProvider(aiProvider)));

            items.add(UItem.asHeader("Provider Timeout & Enablement"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TIMEOUT_PICKER, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_recent, "Per-Provider Request Timeout",
                    "Applies to each provider request before failing over", (timeoutMs / 1000) + "s"));
            for (int i = 0; i < failoverOrder.size(); i++) {
                String p = failoverOrder.get(i);
                boolean en = Boolean.TRUE.equals(enabledProviders.get(p));
                items.add(UItem.asCheck(ID_TOGGLE_BASE + i, "Enable " + providerDisplayName(p)).setChecked(en));
            }
            items.add(UItem.asShadow("At least one provider must stay enabled."));

            items.add(UItem.asHeader("Failover Order (Tap to Move Up)"));
            for (int i = 0; i < failoverOrder.size(); i++) {
                String p = failoverOrder.get(i);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MOVE_BASE + i,
                        i == 0 ? IconBackgroundColors.GREEN.top : IconBackgroundColors.GRAY.top,
                        i == 0 ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.GRAY.bottom,
                        R.drawable.msg_go_up,
                        (i + 1) + ". " + providerDisplayName(p),
                        i == 0 ? "Tried first during Auto Failover" : "Tap to move earlier in failover order",
                        i == 0 ? "Primary" : "Move up"));
            }
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Live Connection Tests"));
            for (int i = 0; i < failoverOrder.size(); i++) {
                String p = failoverOrder.get(i);
                boolean hasSecret = baseline.hasConfiguredSecret(p);
                String statusNote = lastTestStatus.containsKey(p)
                        ? lastTestStatus.get(p)
                        : (hasSecret ? "Worker secret configured • tap to ping" : "Worker secret missing in Cloudflare env");
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_TEST_BASE + i,
                        hasSecret ? IconBackgroundColors.CYAN.top : IconBackgroundColors.RED.top,
                        hasSecret ? IconBackgroundColors.CYAN.bottom : IconBackgroundColors.RED.bottom,
                        R.drawable.msg_retry,
                        "Test " + providerDisplayName(p),
                        statusNote,
                        p.equals(testingProvider) ? "Testing..." : "Test"));
            }
            items.add(UItem.asShadow(formatUpdatedFooter(baseline,
                    "AI keys live only in Cloudflare Worker secrets and are never exposed in student app config.")));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (saving) return;
            if (item.id == ID_STRAT_AUTO) selectProvider("auto");
            else if (item.id == ID_STRAT_OPENROUTER) selectProvider("openrouter");
            else if (item.id == ID_STRAT_GROQ) selectProvider("groq");
            else if (item.id == ID_STRAT_OPENAI) selectProvider("openai");
            else if (item.id == ID_STRAT_GEMINI) selectProvider("gemini");
            else if (item.id == ID_TIMEOUT_PICKER) showTimeoutPicker();
            else if (item.id >= ID_TOGGLE_BASE && item.id < ID_TOGGLE_BASE + failoverOrder.size()) {
                int idx = item.id - ID_TOGGLE_BASE;
                String p = failoverOrder.get(idx);
                boolean next = !Boolean.TRUE.equals(enabledProviders.get(p));
                if (!next) {
                    int enabledCount = 0;
                    for (Boolean b : enabledProviders.values()) if (Boolean.TRUE.equals(b)) enabledCount++;
                    if (enabledCount <= 1) {
                        BulletinFactory.of(this).createErrorBulletin("At least one AI provider must remain enabled.").show();
                        return;
                    }
                }
                enabledProviders.put(p, next);
                refresh();
            } else if (item.id >= ID_MOVE_BASE && item.id < ID_MOVE_BASE + failoverOrder.size()) {
                int idx = item.id - ID_MOVE_BASE;
                if (idx > 0) {
                    String moved = failoverOrder.remove(idx);
                    failoverOrder.add(idx - 1, moved);
                    refresh();
                }
            } else if (item.id >= ID_TEST_BASE && item.id < ID_TEST_BASE + failoverOrder.size()) {
                int idx = item.id - ID_TEST_BASE;
                testProviderConnection(failoverOrder.get(idx));
            }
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
        private static final int ID_CHANNEL = 501;
        private static final int ID_SUPPORT = 502;
        private static final int ID_TEST_CHANNEL = 503;
        private static final int ID_TEST_SUPPORT = 504;

        private final EveAdminModels.AppConfigModel baseline;
        private final OnConfigSaved onSaved;

        private UniversalRecyclerView listView;
        private EveAdminUiChrome.Chrome chrome;
        private EditTextBoldCursor channelInput;
        private EditTextBoldCursor supportInput;
        private LinearLayout channelCard;
        private LinearLayout supportCard;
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

            channelInput = createInput(context, rp, "Announcements channel @username (5-32 chars)",
                    baseline.officialTelegramChannelUsername, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            supportInput = createInput(context, rp, "Support @username (5-32 chars)",
                    baseline.officialTelegramSupportUsername, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            TextWatcher watcher = new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { updateSubtitle(); }
            };
            channelInput.addTextChangedListener(watcher);
            supportInput.addTextChangedListener(watcher);

            channelCard = createInputCard(context, rp, channelInput);
            supportCard = createInputCard(context, rp, supportInput);

            chrome = EveAdminUiChrome.setup(
                    this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, rp,
                    "Telegram Links", "", true, true,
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

        private String normChannel() {
            return normalizeTelegramUsername(channelInput != null && channelInput.getText() != null ? channelInput.getText().toString() : "");
        }

        private String normSupport() {
            return normalizeTelegramUsername(supportInput != null && supportInput.getText() != null ? supportInput.getText().toString() : "");
        }

        private boolean isDirty() {
            return !normChannel().equals(normalizeTelegramUsername(baseline.officialTelegramChannelUsername))
                    || !normSupport().equals(normalizeTelegramUsername(baseline.officialTelegramSupportUsername));
        }

        private void updateSubtitle() {
            if (simpleActionBar == null) return;
            simpleActionBar.setSubtitle(isDirty() ? "Unsaved changes" : "Announcements & support usernames");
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
            items.add(UItem.asHeader("Announcements Channel Username"));
            items.add(UItem.asCustom(ID_CHANNEL, channelCard));
            items.add(UItem.asShadow("Must start with a letter and use 5-32 letters, numbers, or underscores (leading '@' is stripped automatically)."));

            items.add(UItem.asHeader("Official Support Username"));
            items.add(UItem.asCustom(ID_SUPPORT, supportCard));
            items.add(UItem.asShadow("Opened from Settings > Help & Support."));

            items.add(UItem.asHeader("External Link Test"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TEST_CHANNEL, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_openin, "Test Channel Link", "Opens in-app when Telegram is connected, or https://t.me/<username>", "Test"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TEST_SUPPORT, IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_openin, "Test Support Link", "Opens in-app when Telegram is connected, or https://t.me/<username>", "Test"));
            items.add(UItem.asShadow(formatUpdatedFooter(baseline,
                    "Why Telegram credentials/session matter: when an optional MTProto Telegram session is connected, EVE resolves and opens chats natively inside the app and can dispatch channel broadcasts. When MTProto is not connected, links fall back safely to external https://t.me/<username>.")));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (item.id == ID_TEST_CHANNEL) {
                testUsername(normChannel());
            } else if (item.id == ID_TEST_SUPPORT) {
                testUsername(normSupport());
            }
        }

        private void testUsername(String username) {
            if (!isValidTelegramUsernameOrEmpty(username) || username.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin("Enter a valid 5-32 character Telegram username first.").show();
                return;
            }
            if (!org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().openTelegramLinkExternal(this, username)) {
                BulletinFactory.of(this).createErrorBulletin("Unable to open https://t.me/" + username).show();
            }
        }

        private void save() {
            if (saving) return;
            String ch = normChannel();
            String sup = normSupport();
            if (!isValidTelegramUsernameOrEmpty(ch)) {
                BulletinFactory.of(this).createErrorBulletin("Channel username must be 5-32 chars (letters, digits, underscore) starting with a letter.").show();
                return;
            }
            if (!isValidTelegramUsernameOrEmpty(sup)) {
                BulletinFactory.of(this).createErrorBulletin("Support username must be 5-32 chars (letters, digits, underscore) starting with a letter.").show();
                return;
            }
            JSONObject patch = new JSONObject();
            try {
                patch.put("officialTelegramChannelUsername", ch);
                patch.put("officialTelegramSupportUsername", sup);
            } catch (Exception ignored) {
            }
            savePatch(this, patch, "Telegram links saved", onSaved,
                    () -> { saving = true; },
                    () -> { if (!destroyed) saving = false; },
                    () -> { if (!destroyed) saving = false; });
        }

        @Override public void onFragmentDestroy() { destroyed = true; super.onFragmentDestroy(); }
    }

    // =========================================================================
    // Sub-Screen 6 — Legal & App Copy Hub (launches EveAdminContentEditorFragment)
    // =========================================================================
    public static final class LegalCopyHubSubFragment extends BaseFragment {
        private static final int ID_ABOUT = 601;
        private static final int ID_PRIVACY = 602;
        private static final int ID_TERMS = 603;
        private static final int ID_FLOATING = 604;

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
                    "Legal & App Copy", "Hosted pages & community link", true, true,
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
            items.add(UItem.asHeader("Hosted Legal & App Pages"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_ABOUT, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_info, "About EVE",
                    org.telegram.ui.eve.auth.EveBackendClient.DEFAULT_WORKER_BASE_URL + "/legal/about", "Edit"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PRIVACY, IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                    R.drawable.settings_privacy, "Privacy Policy",
                    org.telegram.ui.eve.auth.EveBackendClient.DEFAULT_WORKER_BASE_URL + "/legal/privacy", "Edit"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_TERMS, IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_log, "Terms of Service",
                    org.telegram.ui.eve.auth.EveBackendClient.DEFAULT_WORKER_BASE_URL + "/legal/terms", "Edit"));
            items.add(UItem.asShadow("Each legal page includes a live in-app preview and public Worker URL for Play Store listings."));

            items.add(UItem.asHeader("Home Community Shortcut"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_FLOATING, IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_link, "Floating Community Link",
                    "Configure optional URL button on student home", "Edit"));
            items.add(UItem.asShadow(null));
        }

        private void onClick(UItem item, View view, int pos, float x, float y) {
            if (item.id == ID_ABOUT) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_ABOUT, "About EVE"));
            } else if (item.id == ID_PRIVACY) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_PRIVACY, "Privacy Policy"));
            } else if (item.id == ID_TERMS) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_TERMS, "Terms of Service"));
            } else if (item.id == ID_FLOATING) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminContentEditorFragment(EveAdminContentEditorFragment.MODE_FLOATING_LINK, "Floating Community Link"));
            }
        }
    }
}
