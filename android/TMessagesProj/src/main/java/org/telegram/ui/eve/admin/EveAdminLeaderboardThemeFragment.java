package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EveExamModels;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Telegram-native Leaderboard Appearance editor supporting both Global Default (All Exams)
 * and Per-Exam Override (with Reset to Global Default). Provides a live Hero + Top-3 Podium
 * preview and 4 animated icon slots wired to Telegram's Avatar Constructor & Emoji Keyboard.
 */
public class EveAdminLeaderboardThemeFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;

    private static final int SLOT_HERO = 0;
    private static final int SLOT_RANK1 = 1;
    private static final int SLOT_RANK2 = 2;
    private static final int SLOT_RANK3 = 3;

    private static final int ID_PREVIEW_HEADER = 210;
    private static final int ID_SLOT_HERO = 211;
    private static final int ID_SLOT_RANK1 = 212;
    private static final int ID_SLOT_RANK2 = 213;
    private static final int ID_SLOT_RANK3 = 214;

    private static final int ID_APPLY_ALL = 201;
    private static final int ID_RESET_ALL = 202;
    private static final int ID_RESET_GLOBAL = 203;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final boolean globalMode;
    @Nullable
    private final EveAdminModels.AdminExamItem exam;
    @Nullable
    private final Runnable onSavedCallback;

    private EveExamModels.LeaderboardTheme baselineTheme;
    private EveExamModels.LeaderboardTheme draftTheme;
    private EveExamModels.LeaderboardTheme globalFallbackTheme = EveExamModels.LeaderboardTheme.EMPTY;
    private boolean applyToAllExams = false;
    private boolean saving = false;
    private boolean destroyed = false;
    private int activePickSlot = SLOT_HERO;

    private UniversalRecyclerView listView;
    private LivePodiumPreviewView previewHeader;
    private SlotRowView heroRow;
    private SlotRowView rank1Row;
    private SlotRowView rank2Row;
    private SlotRowView rank3Row;
    private EveTelegramAvatarPicker avatarPicker;

    public EveAdminLeaderboardThemeFragment() {
        this(null, null);
    }

    public EveAdminLeaderboardThemeFragment(
            @Nullable EveAdminModels.AdminExamItem exam,
            @Nullable Runnable onSavedCallback) {
        this.exam = exam;
        this.globalMode = exam == null;
        this.onSavedCallback = onSavedCallback;
        if (exam != null) {
            this.baselineTheme = safeTheme(exam.leaderboardTheme);
        } else {
            EveAdminModels.AppConfigModel cachedCfg = repo.getCachedAppConfig();
            this.baselineTheme = safeTheme(cachedCfg != null ? cachedCfg.leaderboardTheme : null);
        }
        this.draftTheme = this.baselineTheme;
        EveAdminModels.AppConfigModel cachedGlobal = repo.getCachedAppConfig();
        if (cachedGlobal != null && cachedGlobal.leaderboardTheme != null) {
            this.globalFallbackTheme = cachedGlobal.leaderboardTheme;
        }
    }

    @NonNull
    private static EveExamModels.LeaderboardTheme safeTheme(@Nullable EveExamModels.LeaderboardTheme theme) {
        return theme != null ? theme : EveExamModels.LeaderboardTheme.EMPTY;
    }

    public boolean isCustomOverrideActive() {
        return safeTheme(draftTheme).hasCustomIcons();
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
    protected org.telegram.ui.Components.RecyclerListView getListViewForSimpleGlass() {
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

        avatarPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
            @Override
            public void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap) {
                showSafeErrorBulletin("Select an Animated Emoji or Sticker inside Telegram Constructor for leaderboard icons.");
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                if (destroyed) return;
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                applySlotDescriptor(activePickSlot, descriptor);
            }

            @Override
            public void onAnimatedStickerAvatarCaptured(
                    long stickersetId,
                    long stickersetAccessHash,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                if (destroyed) return;
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickerId, backgroundColors);
                applySlotDescriptor(activePickSlot, descriptor);
            }
        });

        previewHeader = new LivePodiumPreviewView(context, rp);
        heroRow = new SlotRowView(context, rp, "Top Hero Animated Icon", "Shown centered above podium", "\uD83C\uDFC6",
                v -> openSlotPicker(SLOT_HERO));
        rank1Row = new SlotRowView(context, rp, "1st Rank Icon", "Center elevated winner badge", "\uD83E\uDD47",
                v -> openSlotPicker(SLOT_RANK1));
        rank2Row = new SlotRowView(context, rp, "2nd Rank Icon", "Left silver podium badge", "\uD83E\uDD48",
                v -> openSlotPicker(SLOT_RANK2));
        rank3Row = new SlotRowView(context, rp, "3rd Rank Icon", "Right bronze podium badge", "\uD83E\uDD49",
                v -> openSlotPicker(SLOT_RANK3));

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                "Leaderboard Appearance",
                buildSubtitle(),
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            handleBack();
                        } else if (id == MENU_SAVE) {
                            saveTheme();
                        }
                    }
                },
                () -> {
                    if (previewHeader != null) previewHeader.updateColors();
                    if (heroRow != null) heroRow.updateColors();
                    if (rank1Row != null) rank1Row.updateColors();
                    if (rank2Row != null) rank2Row.updateColors();
                    if (rank3Row != null) rank3Row.updateColors();
                }
        );
        listView = chrome.listView;
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
        }

        syncPreviewAndRows();
        fragmentView = chrome.rootView;
        loadLatestConfig();
        return chrome.rootView;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (invoked && isDirty()) {
            handleBack();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (avatarPicker != null) {
            avatarPicker.onResume();
        }
    }

    @Override
    public void onPause() {
        if (avatarPicker != null) {
            avatarPicker.onPause();
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (avatarPicker != null) {
            avatarPicker.destroy();
            avatarPicker = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (avatarPicker != null) {
            avatarPicker.onActivityResult(requestCode, resultCode, data);
        }
        super.onActivityResultFragment(requestCode, resultCode, data);
    }

    private String buildSubtitle() {
        if (globalMode) {
            return "Global Default (All Exams)";
        }
        String name = exam != null ? EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) : "Exam";
        return safeTheme(draftTheme).hasCustomIcons()
                ? (name + " • Custom Override")
                : (name + " • Using Global Default");
    }

    private void updateSubtitle() {
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(buildSubtitle());
        }
    }

    private boolean isDirty() {
        return !safeTheme(draftTheme).equals(safeTheme(baselineTheme)) || (globalMode && applyToAllExams);
    }

    private void showSafeErrorBulletin(@NonNull String message) {
        if (!destroyed && getParentActivity() != null && getFragmentView() != null) {
            BulletinFactory.of(this).createErrorBulletin(message).show();
        }
    }

    private void handleBack() {
        if (saving) {
            return;
        }
        if (!isDirty() || getParentActivity() == null) {
            finishFragment();
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        b.setTitle("Discard Changes?");
        b.setMessage("You have unsaved leaderboard icon changes.");
        b.setPositiveButton("Discard", (d, w) -> finishFragment());
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        b.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(b.create());
    }

    private void loadLatestConfig() {
        EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AppConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.AppConfigModel cfg) {
                        if (destroyed || cfg == null) return;
                        globalFallbackTheme = cfg.leaderboardTheme != null
                                ? cfg.leaderboardTheme
                                : EveExamModels.LeaderboardTheme.EMPTY;
                        if (globalMode && !isDirty()) {
                            baselineTheme = globalFallbackTheme;
                            draftTheme = globalFallbackTheme;
                        }
                        syncPreviewAndRows();
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(true);
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        EveErrorReporter.reportAsyncFailure("EveAdminLeaderboardThemeFragment", "loadLatestConfig", message, httpStatus);
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        if (previewHeader != null) {
            items.add(UItem.asCustom(ID_PREVIEW_HEADER, previewHeader));
        }
        items.add(UItem.asShadow(globalMode
                ? "Changes appear globally on Overall Leaderboard and any exam without a custom override."
                : "Leave slots empty to inherit Global Default, or customize any icon specifically for this exam."));

        items.add(UItem.asHeader("Animated Podium Icons"));
        if (heroRow != null) items.add(UItem.asCustom(ID_SLOT_HERO, heroRow));
        if (rank1Row != null) items.add(UItem.asCustom(ID_SLOT_RANK1, rank1Row));
        if (rank2Row != null) items.add(UItem.asCustom(ID_SLOT_RANK2, rank2Row));
        if (rank3Row != null) items.add(UItem.asCustom(ID_SLOT_RANK3, rank3Row));
        items.add(UItem.asShadow("Tap any slot to choose a Telegram Animated Emoji/Sticker Constructor avatar or custom emoji."));

        if (globalMode) {
            items.add(UItem.asHeader("Rollout"));
            items.add(UItem.asCheck(ID_APPLY_ALL, "Apply to All Exams").setChecked(applyToAllExams));
            items.add(UItem.asShadow("When enabled, saving clears per-exam overrides so every exam inherits this theme."));
            if (safeTheme(draftTheme).hasCustomIcons()) {
                items.add(UItem.asButton(ID_RESET_ALL, R.drawable.msg_reset, "Reset All Icons to Default").red());
                items.add(UItem.asShadow(null));
            }
        } else {
            items.add(UItem.asHeader("Override Controls"));
            items.add(UItem.asButton(ID_RESET_GLOBAL, R.drawable.msg_reset, "Reset to Global Default").red());
            items.add(UItem.asShadow("Removes custom icons for this exam and restores the global default leaderboard theme."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_APPLY_ALL) {
            applyToAllExams = !applyToAllExams;
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_RESET_ALL) {
            draftTheme = EveExamModels.LeaderboardTheme.EMPTY;
            syncPreviewAndRows();
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_RESET_GLOBAL) {
            confirmResetExamToGlobal();
        }
    }

    private void openSlotPicker(int slot) {
        if (destroyed || getParentActivity() == null) {
            return;
        }
        activePickSlot = slot;
        String slotTitle = getSlotLabel(slot);
        String currentVal = getSlotValue(draftTheme, slot);
        ArrayList<CharSequence> labels = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        labels.add("Animated Avatar / Sticker Constructor");
        icons.add(R.drawable.msg_sticker);
        labels.add("Telegram Emoji / Custom Emoji");
        icons.add(R.drawable.msg_emoji_activities);
        boolean hasCurrent = !TextUtils.isEmpty(currentVal);
        if (hasCurrent) {
            labels.add("Clear Slot (Use Default)");
            icons.add(R.drawable.msg_delete);
        }
        int[] iconArr = new int[icons.size()];
        for (int i = 0; i < icons.size(); i++) {
            iconArr[i] = icons.get(i);
        }
        boolean[] destructive = hasCurrent ? new boolean[]{false, false, true} : null;
        EveAdminDialogUi.showIconActionSheet(
                this,
                slotTitle,
                labels.toArray(new CharSequence[0]),
                iconArr,
                destructive,
                which -> {
                    if (which == 0) {
                        if (avatarPicker != null) {
                            avatarPicker.openEmojiStickerConstructor(currentVal);
                        }
                    } else if (which == 1) {
                        openEmojiTextPickerDialog(slot, currentVal);
                    } else if (which == 2) {
                        applySlotDescriptor(slot, "");
                    }
                });
    }

    private void openEmojiTextPickerDialog(int slot, @Nullable String currentVal) {
        if (destroyed || getParentActivity() == null) {
            return;
        }
        Context context = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();
        EveAnimatedEmojiHelper.SheetHost host =
                new EveAnimatedEmojiHelper.SheetHost(context, getSlotLabel(slot), rp);

        TextView hint = new TextView(context);
        hint.setText("Pick an animated or standard emoji from Telegram's emoji panel below, then tap Apply.");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        hint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        host.formColumn.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        String initialMarkup = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentVal) == null && currentVal != null
                ? currentVal
                : "";
        EditTextEmoji emojiField = EveAnimatedEmojiHelper.createEditTextEmoji(
                context,
                host.root,
                this,
                "Tap emoji icon to choose \u2728",
                initialMarkup,
                false,
                EditTextEmoji.STYLE_DIALOG,
                rp);
        if (emojiField.getEditText() != null) {
            emojiField.getEditText().setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});
        }
        host.root.registerEditTextEmoji(emojiField);
        host.formColumn.addView(emojiField, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 16));

        LinearLayout actionRow = new LinearLayout(context);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.END);

        final boolean[] destroyedField = new boolean[]{false};
        final Runnable destroyEmojiFieldOnce = () -> {
            if (!destroyedField[0]) {
                destroyedField[0] = true;
                try {
                    emojiField.hidePopup(false);
                } catch (Throwable ignored) {
                }
                emojiField.onDestroy();
            }
        };

        TextView cancelBtn = new TextView(context);
        cancelBtn.setText(LocaleController.getString(R.string.Cancel));
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        cancelBtn.setTypeface(AndroidUtilities.bold());
        cancelBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        cancelBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        cancelBtn.setOnClickListener(v -> host.sheet.dismiss());
        actionRow.addView(cancelBtn);

        TextView applyBtn = new TextView(context);
        applyBtn.setText("Apply");
        applyBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        applyBtn.setTypeface(AndroidUtilities.bold());
        applyBtn.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText, rp));
        applyBtn.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.getColor(Theme.key_featuredStickers_addButton, rp)));
        applyBtn.setPadding(dp(20), dp(10), dp(20), dp(10));
        applyBtn.setOnClickListener(v -> {
            String encoded = emojiField.getEditText() != null
                    ? EveAnimatedEmojiHelper.encode(emojiField.getEditText().getText()).trim()
                    : "";
            host.sheet.dismiss();
            if (!destroyed) {
                applySlotDescriptor(slot, encoded);
            }
        });
        actionRow.addView(applyBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));

        host.formColumn.addView(actionRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        Dialog shown = showDialog(host.sheet, d -> destroyEmojiFieldOnce.run());
        if (shown == null) {
            destroyEmojiFieldOnce.run();
        }
    }

    private void applySlotDescriptor(int slot, @Nullable String value) {
        if (destroyed) {
            return;
        }
        String clean = value != null ? value.trim() : "";
        EveExamModels.LeaderboardTheme cur = safeTheme(draftTheme);
        switch (slot) {
            case SLOT_HERO:
                draftTheme = new EveExamModels.LeaderboardTheme(clean, cur.rank1Icon, cur.rank2Icon, cur.rank3Icon);
                break;
            case SLOT_RANK1:
                draftTheme = new EveExamModels.LeaderboardTheme(cur.heroIcon, clean, cur.rank2Icon, cur.rank3Icon);
                break;
            case SLOT_RANK2:
                draftTheme = new EveExamModels.LeaderboardTheme(cur.heroIcon, cur.rank1Icon, clean, cur.rank3Icon);
                break;
            case SLOT_RANK3:
                draftTheme = new EveExamModels.LeaderboardTheme(cur.heroIcon, cur.rank1Icon, cur.rank2Icon, clean);
                break;
            default:
                break;
        }
        syncPreviewAndRows();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void syncPreviewAndRows() {
        EveExamModels.LeaderboardTheme cur = safeTheme(draftTheme);
        EveExamModels.LeaderboardTheme fallback = safeTheme(globalFallbackTheme);
        EveExamModels.LeaderboardTheme effective = globalMode
                ? cur
                : cur.resolveOver(fallback);
        if (previewHeader != null) {
            String examName = exam != null && exam.examName != null ? exam.examName : "";
            previewHeader.bind(effective, globalMode, examName, cur.hasCustomIcons());
        }
        if (heroRow != null) {
            heroRow.bind("lb_prev_hero", cur.heroIcon, fallback.heroIcon, "\uD83C\uDFC6", globalMode);
        }
        if (rank1Row != null) {
            rank1Row.bind("lb_prev_r1", cur.rank1Icon, fallback.rank1Icon, "\uD83E\uDD47", globalMode);
        }
        if (rank2Row != null) {
            rank2Row.bind("lb_prev_r2", cur.rank2Icon, fallback.rank2Icon, "\uD83E\uDD48", globalMode);
        }
        if (rank3Row != null) {
            rank3Row.bind("lb_prev_r3", cur.rank3Icon, fallback.rank3Icon, "\uD83E\uDD49", globalMode);
        }
        updateSubtitle();
    }

    private void confirmResetExamToGlobal() {
        if (destroyed || saving || exam == null || getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        b.setTitle("Reset to Global Default");
        b.setMessage("Clear custom leaderboard icons for '" + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + "' and use the global theme?");
        b.setPositiveButton("Reset", (d, w) -> performExamReset());
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        b.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(b.create());
    }

    private void performExamReset() {
        if (destroyed || saving || exam == null) {
            return;
        }
        saving = true;
        EveAdminRepository.ResultCallback<EveExamModels.LeaderboardTheme> cb =
                new EveAdminRepository.ResultCallback<EveExamModels.LeaderboardTheme>() {
                    @Override
                    public void onSuccess(EveExamModels.LeaderboardTheme saved) {
                        saving = false;
                        if (destroyed) return;
                        baselineTheme = EveExamModels.LeaderboardTheme.EMPTY;
                        draftTheme = EveExamModels.LeaderboardTheme.EMPTY;
                        syncPreviewAndRows();
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(true);
                        }
                        if (onSavedCallback != null) {
                            onSavedCallback.run();
                        }
                        if (getParentActivity() != null && getFragmentView() != null) {
                            BulletinFactory.of(EveAdminLeaderboardThemeFragment.this)
                                    .createSimpleBulletin(R.raw.ic_save_to_gallery, "Reset to Global Default")
                                    .show();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        saving = false;
                        if (destroyed) return;
                        EveErrorReporter.reportAsyncFailure("EveAdminLeaderboardThemeFragment", "resetToGlobal", message, httpStatus);
                        showSafeErrorBulletin(message != null ? message : "Reset failed");
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveExamModels.LeaderboardTheme saved = repo.saveExamLeaderboardTheme(token, exam.id, EveExamModels.LeaderboardTheme.EMPTY, true);
            repo.postSuccess(cb, saved);
        });
    }

    private void saveTheme() {
        if (destroyed || saving) {
            return;
        }
        saving = true;
        EveAdminRepository.ResultCallback<EveExamModels.LeaderboardTheme> cb =
                new EveAdminRepository.ResultCallback<EveExamModels.LeaderboardTheme>() {
                    @Override
                    public void onSuccess(EveExamModels.LeaderboardTheme saved) {
                        saving = false;
                        if (destroyed) return;
                        baselineTheme = saved != null ? saved : draftTheme;
                        draftTheme = baselineTheme;
                        applyToAllExams = false;
                        if (globalMode) {
                            globalFallbackTheme = baselineTheme;
                        }
                        syncPreviewAndRows();
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(true);
                        }
                        if (onSavedCallback != null) {
                            onSavedCallback.run();
                        }
                        EveAdminUiChrome.safeFinishWithBulletin(EveAdminLeaderboardThemeFragment.this, "Leaderboard appearance saved");
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        saving = false;
                        if (destroyed) return;
                        EveErrorReporter.reportAsyncFailure("EveAdminLeaderboardThemeFragment", "saveTheme", message, httpStatus);
                        showSafeErrorBulletin(message != null ? message : "Could not save leaderboard appearance");
                    }
                };
        final EveExamModels.LeaderboardTheme toSave = draftTheme;
        final boolean applyAll = applyToAllExams;
        if (globalMode) {
            repo.runWithAdminToken(cb, token -> {
                EveExamModels.LeaderboardTheme saved = repo.saveGlobalLeaderboardTheme(token, toSave, applyAll);
                repo.postSuccess(cb, saved);
            });
        } else {
            final String targetExamId = exam != null ? exam.id : "";
            repo.runWithAdminToken(cb, token -> {
                EveExamModels.LeaderboardTheme saved = repo.saveExamLeaderboardTheme(token, targetExamId, toSave, false);
                repo.postSuccess(cb, saved);
            });
        }
    }

    private static String getSlotLabel(int slot) {
        switch (slot) {
            case SLOT_HERO:
                return "Top Hero Animated Icon";
            case SLOT_RANK1:
                return "1st Rank Icon";
            case SLOT_RANK2:
                return "2nd Rank Icon";
            case SLOT_RANK3:
                return "3rd Rank Icon";
            default:
                return "Leaderboard Icon";
        }
    }

    private static String getSlotValue(@Nullable EveExamModels.LeaderboardTheme theme, int slot) {
        EveExamModels.LeaderboardTheme safe = safeTheme(theme);
        switch (slot) {
            case SLOT_HERO:
                return safe.heroIcon;
            case SLOT_RANK1:
                return safe.rank1Icon;
            case SLOT_RANK2:
                return safe.rank2Icon;
            case SLOT_RANK3:
                return safe.rank3Icon;
            default:
                return "";
        }
    }

    private static final class LivePodiumPreviewView extends LinearLayout {
        private final Theme.ResourcesProvider rp;
        private final TextView scopeBadge;
        private final BackupImageView heroAnimView;
        private final AnimatedEmojiSpan.TextViewEmojis heroEmojiView;
        private final BackupImageView rank1AnimView;
        private final AnimatedEmojiSpan.TextViewEmojis rank1EmojiView;
        private final BackupImageView rank2AnimView;
        private final AnimatedEmojiSpan.TextViewEmojis rank2EmojiView;
        private final BackupImageView rank3AnimView;
        private final AnimatedEmojiSpan.TextViewEmojis rank3EmojiView;
        private final View[] podiumCards = new View[3];
        private final TextView[] rankTitles = new TextView[3];

        LivePodiumPreviewView(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(16), dp(16), dp(16), dp(18));

            scopeBadge = new TextView(context);
            scopeBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            scopeBadge.setTypeface(AndroidUtilities.bold());
            scopeBadge.setPadding(dp(12), dp(4), dp(12), dp(4));
            addView(scopeBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            FrameLayout heroBox = new FrameLayout(context);
            heroAnimView = new BackupImageView(context);
            heroAnimView.setRoundRadius(dp(34));
            heroBox.addView(heroAnimView, LayoutHelper.createFrame(68, 68, Gravity.CENTER));
            heroEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            heroEmojiView.setGravity(Gravity.CENTER);
            heroBox.addView(heroEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            addView(heroBox, LayoutHelper.createLinear(76, 76, 0, 0, 0, 12));

            LinearLayout podiumRow = new LinearLayout(context);
            podiumRow.setOrientation(HORIZONTAL);
            podiumRow.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);

            int[] order = new int[]{1, 0, 2}; // 2nd left, 1st center, 3rd right
            String[] labels = new String[]{"1st Place", "2nd Place", "3rd Place"};
            BackupImageView[] animSlots = new BackupImageView[3];
            AnimatedEmojiSpan.TextViewEmojis[] emojiSlots = new AnimatedEmojiSpan.TextViewEmojis[3];

            for (int pos = 0; pos < 3; pos++) {
                int rankIdx = order[pos];
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(VERTICAL);
                card.setGravity(Gravity.CENTER_HORIZONTAL);
                int topPad = rankIdx == 0 ? dp(14) : dp(10);
                card.setPadding(dp(8), topPad, dp(8), dp(10));

                FrameLayout badgeFrame = new FrameLayout(context);
                int iconSizeDp = rankIdx == 0 ? 44 : 38;
                BackupImageView bImg = new BackupImageView(context);
                bImg.setRoundRadius(dp(iconSizeDp / 2f));
                badgeFrame.addView(bImg, LayoutHelper.createFrame(iconSizeDp, iconSizeDp, Gravity.CENTER));

                AnimatedEmojiSpan.TextViewEmojis eTv = EveAnimatedEmojiHelper.createEmojiTextView(context);
                eTv.setGravity(Gravity.CENTER);
                badgeFrame.addView(eTv, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

                animSlots[rankIdx] = bImg;
                emojiSlots[rankIdx] = eTv;
                card.addView(badgeFrame, LayoutHelper.createLinear(iconSizeDp + 4, iconSizeDp + 4, 0, 0, 0, 6));

                TextView t = new TextView(context);
                t.setText(labels[rankIdx]);
                t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                t.setTypeface(AndroidUtilities.bold());
                t.setGravity(Gravity.CENTER);
                rankTitles[rankIdx] = t;
                card.addView(t, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

                podiumCards[rankIdx] = card;
                int topMargin = rankIdx == 0 ? 0 : dp(14);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f);
                lp.leftMargin = dp(4);
                lp.rightMargin = dp(4);
                lp.topMargin = topMargin;
                podiumRow.addView(card, lp);
            }

            rank1AnimView = animSlots[0];
            rank1EmojiView = emojiSlots[0];
            rank2AnimView = animSlots[1];
            rank2EmojiView = emojiSlots[1];
            rank3AnimView = animSlots[2];
            rank3EmojiView = emojiSlots[2];

            addView(podiumRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        void bind(
                @NonNull EveExamModels.LeaderboardTheme theme,
                boolean isGlobal,
                @NonNull String examName,
                boolean hasOverride) {
            if (isGlobal) {
                scopeBadge.setText("Live Preview • Global Default");
            } else {
                String clean = EveAnimatedEmojiHelper.stripMarkupToPlainText(examName);
                scopeBadge.setText((hasOverride ? "Live Preview • Custom Override" : "Live Preview • Inheriting Global")
                        + (clean.isEmpty() ? "" : (" (" + clean + ")")));
            }
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(heroAnimView, heroEmojiView, "lb_adm_hero", theme.heroIcon, "\uD83C\uDFC6", 68, 48);
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(rank1AnimView, rank1EmojiView, "lb_adm_r1", theme.rank1Icon, "\uD83E\uDD47", 44, 30);
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(rank2AnimView, rank2EmojiView, "lb_adm_r2", theme.rank2Icon, "\uD83E\uDD48", 38, 26);
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(rank3AnimView, rank3EmojiView, "lb_adm_r3", theme.rank3Icon, "\uD83E\uDD49", 38, 26);
        }

        void updateColors() {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
            scopeBadge.setTextColor(accent);
            scopeBadge.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.12f)));

            int[] ringColors = new int[]{0xFFF4B400, 0xFF9AA4B2, 0xFFCD7F32};
            for (int i = 0; i < 3; i++) {
                if (podiumCards[i] != null) {
                    GradientDrawable bg = new GradientDrawable();
                    bg.setCornerRadius(dp(14));
                    bg.setColor(Theme.multAlpha(ringColors[i], Theme.isCurrentThemeDark() ? 0.18f : 0.10f));
                    bg.setStroke(dp(1.2f), Theme.multAlpha(ringColors[i], 0.45f));
                    podiumCards[i].setBackground(bg);
                }
                if (rankTitles[i] != null) {
                    rankTitles[i].setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                }
            }
        }
    }

    private static final class SlotRowView extends LinearLayout {
        private final Theme.ResourcesProvider rp;
        private final TextView titleTv;
        private final TextView subtitleTv;
        private final BackupImageView animView;
        private final AnimatedEmojiSpan.TextViewEmojis emojiView;
        private final FrameLayout previewFrame;
        private final View divider;
        private final String baseSubtitle;

        SlotRowView(
                Context context,
                Theme.ResourcesProvider rp,
                String title,
                String baseSubtitle,
                String fallbackEmoji,
                OnClickListener onClick) {
            super(context);
            this.rp = rp;
            this.baseSubtitle = baseSubtitle;
            setOrientation(VERTICAL);
            setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            setOnClickListener(onClick);

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(20), dp(12), dp(18), dp(12));

            LinearLayout textCol = new LinearLayout(context);
            textCol.setOrientation(VERTICAL);
            titleTv = new TextView(context);
            titleTv.setText(title);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleTv.setTypeface(AndroidUtilities.bold());
            textCol.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitleTv = new TextView(context);
            subtitleTv.setText(baseSubtitle);
            subtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            textCol.addView(subtitleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            row.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 12, 0));

            previewFrame = new FrameLayout(context);
            animView = new BackupImageView(context);
            animView.setRoundRadius(dp(18));
            previewFrame.addView(animView, LayoutHelper.createFrame(36, 36, Gravity.CENTER));
            emojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            emojiView.setGravity(Gravity.CENTER);
            previewFrame.addView(emojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            row.addView(previewFrame, LayoutHelper.createLinear(44, 44));

            addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            divider = new View(context);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, 1);
            divLp.leftMargin = dp(20);
            addView(divider, divLp);

            bind("init", "", "", fallbackEmoji, true);
            updateColors();
        }

        void bind(String seed, String slotValue, String globalFallback, String hardFallback, boolean globalMode) {
            String effective = !TextUtils.isEmpty(slotValue) ? slotValue : (!globalMode ? globalFallback : "");
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(animView, emojiView, seed, effective, hardFallback, 36, 26);

            String status;
            if (!TextUtils.isEmpty(slotValue)) {
                status = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(slotValue) != null
                        ? "Custom: Telegram Animated Avatar/Sticker"
                        : "Custom Emoji Selected";
            } else if (!globalMode && !TextUtils.isEmpty(globalFallback)) {
                status = "Using Global Default (tap to override)";
            } else {
                status = baseSubtitle;
            }
            subtitleTv.setText(status);
        }

        void updateColors() {
            setBackground(Theme.createSelectorWithBackgroundDrawable(
                    Theme.getColor(Theme.key_windowBackgroundWhite, rp),
                    Theme.getColor(Theme.key_listSelector, rp)));
            titleTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            subtitleTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            previewFrame.setBackground(Theme.createRoundRectDrawable(
                    dp(12),
                    Theme.getColor(Theme.key_windowBackgroundGray, rp)));
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        }
    }
}
