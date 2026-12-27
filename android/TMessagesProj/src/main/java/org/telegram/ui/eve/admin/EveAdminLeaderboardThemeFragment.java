package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.exams.EveExamModels;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-native Leaderboard Appearance editor supporting 3 apply scopes:
 * Global Default / Single Exam, All Exams (Global), and Selected Exams (multi-select).
 * Provides a live Hero + Top-3 Podium preview and 4 animated icon slots wired to
 * Telegram's Avatar Constructor & Emoji Keyboard.
 */
public class EveAdminLeaderboardThemeFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;

    private static final int SLOT_HERO = 0;
    private static final int SLOT_RANK1 = 1;
    private static final int SLOT_RANK2 = 2;
    private static final int SLOT_RANK3 = 3;

    private static final int SCOPE_SINGLE_OR_GLOBAL = 0;
    private static final int SCOPE_ALL_EXAMS = 1;
    private static final int SCOPE_SELECTED_EXAMS = 2;

    private static final int ID_PREVIEW_HEADER = 210;
    private static final int ID_LIVE_PREVIEW = 215;
    private static final int ID_SHOW_RANK_DELTA = 216;

    private static final int ID_SCOPE_SINGLE = 200;
    private static final int ID_SCOPE_ALL = 201;
    private static final int ID_RESET_ALL = 202;
    private static final int ID_RESET_GLOBAL = 203;
    private static final int ID_SCOPE_SELECTED = 204;
    private static final int ID_PICK_EXAMS = 205;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final boolean globalMode;
    @Nullable
    private final EveAdminModels.AdminExamItem exam;
    @Nullable
    private final Runnable onSavedCallback;

    private EveExamModels.LeaderboardTheme baselineTheme;
    private EveExamModels.LeaderboardTheme draftTheme;
    private EveExamModels.LeaderboardTheme globalFallbackTheme = EveExamModels.LeaderboardTheme.EMPTY;
    private boolean baselineShowRankDelta = true;
    private boolean draftShowRankDelta = true;
    private int applyScope = SCOPE_SINGLE_OR_GLOBAL;
    private final LinkedHashSet<String> selectedExamIds = new LinkedHashSet<>();
    private List<EveAdminModels.AdminExamItem> catalogExams = Collections.emptyList();
    private boolean saving = false;
    private boolean destroyed = false;
    private int activePickSlot = SLOT_HERO;

    private UniversalRecyclerView listView;
    private LivePodiumPreviewView previewHeader;
    private EveTelegramAvatarPicker avatarPicker;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadLatestConfig);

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
        if (cachedGlobal != null) {
            if (cachedGlobal.leaderboardTheme != null) {
                this.globalFallbackTheme = cachedGlobal.leaderboardTheme;
            }
            this.baselineShowRankDelta = cachedGlobal.showLeaderboardRankDelta;
            this.draftShowRankDelta = cachedGlobal.showLeaderboardRankDelta;
        }
        if (exam != null && !TextUtils.isEmpty(exam.id)) {
            this.selectedExamIds.add(exam.id);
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
                    @Nullable String stickersetShortName,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                if (destroyed) return;
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickersetShortName, stickerId, backgroundColors, null);
                applySlotDescriptor(activePickSlot, descriptor);
            }
        });
        avatarPicker.setHideBackgroundPicker(true);

        previewHeader = new LivePodiumPreviewView(context, rp, this::openSlotPicker);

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
                }
        );
        listView = chrome.listView;
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
        }

        EveAdminRepository.ExamsCatalogData cachedCatalog = repo.getCachedExamsCatalog();
        if (cachedCatalog != null && !cachedCatalog.exams.isEmpty()) {
            this.catalogExams = cachedCatalog.exams;
        } else {
            EveAdminModels.DashboardSnapshot cachedSnap = repo.getCachedSnapshot();
            if (cachedSnap != null && !cachedSnap.exams.isEmpty()) {
                this.catalogExams = cachedSnap.exams;
            }
        }

        syncPreviewAndRows();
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
        if (previewHeader != null) {
            previewHeader.setAnimationsPaused(false);
        }
        if (avatarPicker != null) {
            avatarPicker.onResume();
        }
    }

    @Override
    public void onPause() {
        if (previewHeader != null) {
            previewHeader.setAnimationsPaused(true);
        }
        if (avatarPicker != null) {
            avatarPicker.onPause();
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        if (previewHeader != null) {
            previewHeader.detachAnimatedVisuals();
            previewHeader = null;
        }
        if (fragmentView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) fragmentView).destroyEmojiFields();
        }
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
        String name = exam != null && !TextUtils.isEmpty(exam.examName) ? exam.examName : "Exam";
        return safeTheme(draftTheme).hasCustomIcons()
                ? (name + " • Custom Override")
                : (name + " • Using Global Default");
    }

    private void updateSubtitle() {
        if (simpleActionBar != null) {
            EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, "Leaderboard Appearance", buildSubtitle());
        }
    }

    private boolean isDirty() {
        return !safeTheme(draftTheme).equals(safeTheme(baselineTheme))
                || draftShowRankDelta != baselineShowRankDelta
                || applyScope != SCOPE_SINGLE_OR_GLOBAL;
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
                        if (!isDirty()) {
                            baselineShowRankDelta = cfg.showLeaderboardRankDelta;
                            draftShowRankDelta = cfg.showLeaderboardRankDelta;
                            if (globalMode) {
                                baselineTheme = globalFallbackTheme;
                                draftTheme = globalFallbackTheme;
                            }
                        }
                        syncPreviewAndRows();
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(EveAdminLeaderboardThemeFragment.this));
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        EveErrorReporter.reportAsyncFailure("EveAdminLeaderboardThemeFragment", "loadLatestConfig", message, httpStatus);
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppConfig(token)));

        EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData> catCb =
                new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
                    @Override
                    public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                        if (destroyed || data == null || data.exams.isEmpty()) return;
                        catalogExams = data.exams;
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(EveAdminLeaderboardThemeFragment.this));
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                    }
                };
        repo.loadExamsCatalogAsync(catCb);
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);
        if (previewHeader != null) {
            items.add(UItem.asCustom(ID_PREVIEW_HEADER, previewHeader));
        }
        items.add(UItem.asShadow("Tap Hero or Rank #1, #2, #3 directly above to pick, replace, or clear Sticker / Animated Emoji."));

        items.add(UItem.asHeader("Leaderboard Display"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LIVE_PREVIEW,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_openin,
                "Live Preview",
                "Open student list view with sample data",
                "Preview"));
        items.add(UItem.asCheck(ID_SHOW_RANK_DELTA, "Show Rank Delta (\u25B2 / \u25BC)")
                .setChecked(draftShowRankDelta));
        items.add(UItem.asShadow("Show or hide rank movement arrows on the student leaderboard globally."));

        items.add(UItem.asHeader("Apply Scope"));
        items.add(UItem.asRadio(
                ID_SCOPE_SINGLE,
                globalMode ? "Global Default Only" : "This Exam Only")
                .setChecked(applyScope == SCOPE_SINGLE_OR_GLOBAL));
        items.add(UItem.asRadio(
                ID_SCOPE_ALL,
                "Apply to All Exams")
                .setChecked(applyScope == SCOPE_ALL_EXAMS));
        items.add(UItem.asRadio(
                ID_SCOPE_SELECTED,
                "Selected Exams" + (selectedExamIds.isEmpty() ? "..." : (" (" + selectedExamIds.size() + ")")))
                .setChecked(applyScope == SCOPE_SELECTED_EXAMS));
        if (applyScope == SCOPE_SELECTED_EXAMS) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PICK_EXAMS,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_list,
                    "Choose Exams",
                    selectedExamIds.isEmpty()
                            ? "Tap to pick specific exams"
                            : (selectedExamIds.size() + " exam" + (selectedExamIds.size() == 1 ? "" : "s") + " selected"),
                    selectedExamIds.isEmpty() ? "Pick" : String.valueOf(selectedExamIds.size())));
        }
        items.add(UItem.asShadow(null));

        if (globalMode) {
            if (safeTheme(draftTheme).hasCustomIcons()) {
                items.add(UItem.asButton(ID_RESET_ALL, R.drawable.msg_reset, "Reset to Default").red());
                items.add(UItem.asShadow(null));
            }
        } else {
            items.add(UItem.asHeader("Override Controls"));
            items.add(UItem.asButton(ID_RESET_GLOBAL, R.drawable.msg_reset, "Reset to Default").red());
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_LIVE_PREVIEW) {
            openLivePreview();
        } else if (item.id == ID_SHOW_RANK_DELTA) {
            draftShowRankDelta = !draftShowRankDelta;
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_SCOPE_SINGLE) {
            applyScope = SCOPE_SINGLE_OR_GLOBAL;
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_SCOPE_ALL) {
            applyScope = SCOPE_ALL_EXAMS;
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_SCOPE_SELECTED) {
            applyScope = SCOPE_SELECTED_EXAMS;
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
            if (selectedExamIds.isEmpty() || catalogExams.size() > 1) {
                showMultiSelectExamsSheet();
            }
        } else if (item.id == ID_PICK_EXAMS) {
            showMultiSelectExamsSheet();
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
                host.root.pauseEmojiFields();
                host.root.destroyEmojiFields();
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
        host.sheet.setOnShowListener(d -> host.root.resumeEmojiFields());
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

    private void showMultiSelectExamsSheet() {
        android.app.Activity act = getParentActivity();
        if (destroyed || act == null) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        if (catalogExams.isEmpty()) {
            showSafeErrorBulletin("Exams catalog is still loading. Try again in a moment.");
            return;
        }

        final LinkedHashSet<String> pending = new LinkedHashSet<>(selectedExamIds);
        if (exam != null && !TextUtils.isEmpty(exam.id) && pending.isEmpty()) {
            pending.add(exam.id);
        }

        BottomSheet sheet = new BottomSheet(act, true, rp);
        sheet.setApplyBottomPadding(false);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.getColor(Theme.key_dialogBackground, rp));

        LinearLayout headerRow = new LinearLayout(act);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(dp(20), dp(14), dp(16), dp(8));

        TextView titleTv = new TextView(act);
        titleTv.setText("Select Exams");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        headerRow.addView(titleTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView toggleAllBtn = new TextView(act);
        toggleAllBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        toggleAllBtn.setTypeface(AndroidUtilities.bold());
        toggleAllBtn.setTextColor(Theme.getColor(Theme.key_dialogTextBlue, rp));
        toggleAllBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        headerRow.addView(toggleAllBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        EditTextBoldCursor searchInput = new EditTextBoldCursor(act);
        searchInput.setHint("Search exams...");
        searchInput.setSingleLine(true);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        searchInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        searchInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        searchInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
        searchInput.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, rp),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp),
                Theme.getColor(Theme.key_text_RedRegular, rp));
        root.addView(searchInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 0, 20, 8));

        // R11/R19: Telegram-native recycled RecyclerListView + SelectionAdapter instead of eager ScrollView/removeAllViews().
        final List<EveAdminModels.AdminExamItem> filtered = new ArrayList<>(catalogExams);
        RecyclerListView recycler = new RecyclerListView(act, rp);
        recycler.setLayoutManager(new LinearLayoutManager(act, LinearLayoutManager.VERTICAL, false));
        root.addView(recycler, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, dp(320)));

        TextView applyBtn = new TextView(act);
        applyBtn.setGravity(Gravity.CENTER);
        applyBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        applyBtn.setTypeface(AndroidUtilities.bold());
        applyBtn.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText, rp));
        applyBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(10),
                Theme.getColor(Theme.key_featuredStickers_addButton, rp),
                Theme.getColor(Theme.key_featuredStickers_addButtonPressed, rp)));
        root.addView(applyBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46, 16, 10, 16, 16));

        Runnable refreshControls = () -> {
            boolean allSelected = pending.size() >= catalogExams.size();
            toggleAllBtn.setText(allSelected ? "Clear All" : "Select All");
            applyBtn.setText("Done (" + pending.size() + " Selected)");
            applyBtn.setAlpha(pending.isEmpty() ? 0.5f : 1f);
        };

        final RecyclerListView.SelectionAdapter adapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder viewHolder) {
                return true;
            }

            @Override
            public int getItemCount() {
                return filtered.size();
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                CheckBoxCell cell = new CheckBoxCell(parent.getContext(), CheckBoxCell.TYPE_CHECK_BOX_DEFAULT, rp);
                cell.setBackground(Theme.getSelectorDrawable(false));
                cell.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));
                return new RecyclerListView.Holder(cell);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
                if (position < 0 || position >= filtered.size()) return;
                CheckBoxCell cell = (CheckBoxCell) viewHolder.itemView;
                EveAdminModels.AdminExamItem item = filtered.get(position);
                String statusBadge = item.isArchived() ? "Archived" : (item.isPaused() ? "Paused" : item.category);
                boolean checked = pending.contains(item.id);
                cell.setText(
                        EveAnimatedEmojiHelper.decode(item.examName, cell.getTextView().getPaint().getFontMetricsInt()),
                        statusBadge,
                        checked,
                        position < filtered.size() - 1,
                        false);
            }
        };
        recycler.setAdapter(adapter);
        recycler.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= filtered.size()) return;
            EveAdminModels.AdminExamItem item = filtered.get(position);
            CheckBoxCell cell = (CheckBoxCell) view;
            boolean next = !pending.contains(item.id);
            cell.setChecked(next, true);
            if (next) {
                pending.add(item.id);
            } else {
                pending.remove(item.id);
            }
            refreshControls.run();
        });

        Runnable rebuildRows = () -> {
            filtered.clear();
            String q = searchInput.getText() != null ? searchInput.getText().toString().trim().toLowerCase(Locale.US) : "";
            for (int i = 0; i < catalogExams.size(); i++) {
                EveAdminModels.AdminExamItem item = catalogExams.get(i);
                String plain = EveAnimatedEmojiHelper.stripMarkupToPlainText(item.examName);
                if (!q.isEmpty()
                        && !plain.toLowerCase(Locale.US).contains(q)
                        && !item.category.toLowerCase(Locale.US).contains(q)) {
                    continue;
                }
                filtered.add(item);
            }
            adapter.notifyDataSetChanged();
            refreshControls.run();
        };

        toggleAllBtn.setOnClickListener(v -> {
            if (pending.size() >= catalogExams.size()) {
                pending.clear();
            } else {
                for (EveAdminModels.AdminExamItem ex : catalogExams) {
                    pending.add(ex.id);
                }
            }
            rebuildRows.run();
        });

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                rebuildRows.run();
            }
        });

        applyBtn.setOnClickListener(v -> {
            if (pending.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin("Select at least one exam.").show();
                return;
            }
            selectedExamIds.clear();
            selectedExamIds.addAll(pending);
            applyScope = SCOPE_SELECTED_EXAMS;
            sheet.dismiss();
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        });

        rebuildRows.run();
        sheet.setCustomView(root);
        sheet.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(searchInput));
        showDialog(sheet);
    }

    private void saveTheme() {
        if (destroyed || saving) {
            return;
        }
        if (applyScope == SCOPE_SELECTED_EXAMS && selectedExamIds.isEmpty()) {
            showMultiSelectExamsSheet();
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
                        baselineShowRankDelta = draftShowRankDelta;
                        applyScope = SCOPE_SINGLE_OR_GLOBAL;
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
        final boolean deltaToggleVal = draftShowRankDelta;
        final boolean deltaChanged = draftShowRankDelta != baselineShowRankDelta;
        final int scopeSnapshot = applyScope;
        final List<String> selectedSnapshot = scopeSnapshot == SCOPE_SELECTED_EXAMS
                ? new ArrayList<>(selectedExamIds)
                : null;
        if (scopeSnapshot == SCOPE_ALL_EXAMS) {
            repo.runWithAdminToken(cb, token -> {
                EveExamModels.LeaderboardTheme saved = repo.saveGlobalLeaderboardTheme(
                        token, toSave, true, null, true, deltaToggleVal);
                repo.postSuccess(cb, saved);
            });
        } else if (globalMode) {
            boolean updateGlobalOnly = scopeSnapshot == SCOPE_SINGLE_OR_GLOBAL;
            repo.runWithAdminToken(cb, token -> {
                EveExamModels.LeaderboardTheme saved = repo.saveGlobalLeaderboardTheme(
                        token, toSave, false, selectedSnapshot, updateGlobalOnly, deltaToggleVal);
                repo.postSuccess(cb, saved);
            });
        } else {
            final String targetExamId = exam != null ? exam.id : "";
            repo.runWithAdminToken(cb, token -> {
                EveExamModels.LeaderboardTheme saved = repo.saveExamLeaderboardTheme(
                        token, targetExamId, toSave, false, selectedSnapshot);
                if (deltaChanged) {
                    repo.saveGlobalLeaderboardTheme(token, globalFallbackTheme, false, null, false, deltaToggleVal);
                }
                repo.postSuccess(cb, saved);
            });
        }
    }

    private void openLivePreview() {
        EveExamModels.LeaderboardTheme cur = safeTheme(draftTheme);
        EveExamModels.LeaderboardTheme fallback = safeTheme(globalFallbackTheme);
        EveExamModels.LeaderboardTheme effective = globalMode ? cur : cur.resolveOver(fallback);
        String previewTitle = (!globalMode && exam != null && !TextUtils.isEmpty(exam.examName))
                ? (exam.examName + " (Preview)")
                : "Leaderboard Preview";
        EveAdminUiChrome.safePresentFragment(
                this,
                org.telegram.ui.eve.exams.EveLeaderboardFragment.createSyntheticPreview(
                        effective, draftShowRankDelta, previewTitle));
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

    private interface SlotTapListener {
        void onSlotTapped(int slot);
    }

    private static final class LivePodiumPreviewView extends LinearLayout {
        private final Theme.ResourcesProvider rp;
        private final SlotTapListener slotTapListener;
        private final AnimatedEmojiSpan.TextViewEmojis scopeBadge;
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

        LivePodiumPreviewView(Context context, Theme.ResourcesProvider rp, SlotTapListener slotTapListener) {
            super(context);
            this.rp = rp;
            this.slotTapListener = slotTapListener;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(16), dp(14), dp(16), dp(18));

            scopeBadge = EveAnimatedEmojiHelper.createEmojiTextView(context);
            scopeBadge.setCacheType(AnimatedEmojiDrawable.CACHE_TYPE_AVATAR_CONSTRUCTOR_PREVIEW2);
            scopeBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            scopeBadge.setTypeface(AndroidUtilities.bold());
            scopeBadge.setPadding(dp(12), dp(4), dp(12), dp(4));
            addView(scopeBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            FrameLayout heroBox = new FrameLayout(context);
            heroBox.setClickable(true);
            heroBox.setOnClickListener(v -> {
                if (this.slotTapListener != null) {
                    this.slotTapListener.onSlotTapped(SLOT_HERO);
                }
            });
            heroAnimView = new BackupImageView(context);
            heroAnimView.setRoundRadius(0);
            heroAnimView.setClipToOutline(false);
            heroBox.addView(heroAnimView, LayoutHelper.createFrame(88, 88, Gravity.CENTER));
            heroEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            heroEmojiView.setGravity(Gravity.CENTER);
            heroBox.addView(heroEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            addView(heroBox, LayoutHelper.createLinear(92, 92, 0, 0, 0, 12));

            LinearLayout podiumRow = new LinearLayout(context);
            podiumRow.setOrientation(HORIZONTAL);
            podiumRow.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);

            int[] order = new int[]{1, 0, 2}; // 2nd left, 1st center, 3rd right
            int[] slotByRankIdx = new int[]{SLOT_RANK1, SLOT_RANK2, SLOT_RANK3};
            String[] labels = new String[]{"1st Place", "2nd Place", "3rd Place"};
            BackupImageView[] animSlots = new BackupImageView[3];
            AnimatedEmojiSpan.TextViewEmojis[] emojiSlots = new AnimatedEmojiSpan.TextViewEmojis[3];

            for (int pos = 0; pos < 3; pos++) {
                int rankIdx = order[pos];
                final int tapSlot = slotByRankIdx[rankIdx];
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(VERTICAL);
                card.setGravity(Gravity.CENTER_HORIZONTAL);
                card.setClickable(true);
                card.setOnClickListener(v -> {
                    if (this.slotTapListener != null) {
                        this.slotTapListener.onSlotTapped(tapSlot);
                    }
                });
                int topPad = rankIdx == 0 ? dp(14) : dp(10);
                card.setPadding(dp(8), topPad, dp(8), dp(10));

                FrameLayout badgeFrame = new FrameLayout(context);
                int iconSizeDp = rankIdx == 0 ? 52 : 44;
                BackupImageView bImg = new BackupImageView(context);
                bImg.setRoundRadius(0);
                bImg.setClipToOutline(false);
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
                String cleanRaw = examName != null ? examName.trim() : "";
                String badgeText = (hasOverride ? "Live Preview • Custom Override" : "Live Preview • Inheriting Global")
                        + (cleanRaw.isEmpty() ? "" : (" (" + cleanRaw + ")"));
                EveAnimatedEmojiHelper.bindText(scopeBadge, badgeText);
            }
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(heroAnimView, heroEmojiView, "lb_adm_hero", theme.heroIcon, "\uD83C\uDFC6", 88, 60, rp);
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(rank1AnimView, rank1EmojiView, "lb_adm_r1", theme.rank1Icon, "\uD83E\uDD47", 52, 34, rp);
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(rank2AnimView, rank2EmojiView, "lb_adm_r2", theme.rank2Icon, "\uD83E\uDD48", 44, 30, rp);
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(rank3AnimView, rank3EmojiView, "lb_adm_r3", theme.rank3Icon, "\uD83E\uDD49", 44, 30, rp);
        }

        void setAnimationsPaused(boolean paused) {
            EveAdminAvatarChrome.pauseAnimatedVisual(heroAnimView, paused);
            EveAdminAvatarChrome.pauseAnimatedVisual(rank1AnimView, paused);
            EveAdminAvatarChrome.pauseAnimatedVisual(rank2AnimView, paused);
            EveAdminAvatarChrome.pauseAnimatedVisual(rank3AnimView, paused);
        }

        void detachAnimatedVisuals() {
            EveAdminAvatarChrome.detachAnimatedVisual(heroAnimView);
            EveAdminAvatarChrome.detachAnimatedVisual(rank1AnimView);
            EveAdminAvatarChrome.detachAnimatedVisual(rank2AnimView);
            EveAdminAvatarChrome.detachAnimatedVisual(rank3AnimView);
        }

        @Override
        protected void onDetachedFromWindow() {
            detachAnimatedVisuals();
            super.onDetachedFromWindow();
        }

        void updateColors() {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
            scopeBadge.setTextColor(accent);
            scopeBadge.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.12f)));

            int[] ringColors = new int[]{
                    Theme.getColor(Theme.key_statisticChartLine_golden, rp),
                    Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp),
                    Theme.getColor(Theme.key_statisticChartLine_orange, rp)
            };
            for (int i = 0; i < 3; i++) {
                if (podiumCards[i] != null) {
                    podiumCards[i].setBackground(Theme.createRoundRectDrawable(
                            dp(14),
                            Theme.multAlpha(ringColors[i], Theme.isCurrentThemeDark() ? 0.20f : 0.12f)));
                }
                if (rankTitles[i] != null) {
                    rankTitles[i].setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                }
            }
        }
    }
}
