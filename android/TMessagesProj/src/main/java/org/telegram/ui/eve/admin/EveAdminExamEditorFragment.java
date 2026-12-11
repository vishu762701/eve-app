package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Full-screen Telegram-native Exam & Sub-Exam Editor modeled on ChannelEditActivity.
 * Supports Create Exam, Edit Exam Settings, and Create Sub-Exam with Outlined fields,
 * emoji-capable exam titles, inline validation, ActionBar checkmark + spinner,
 * keyboard auto-focus, Discard Changes guard, and BulletinFactory feedback.
 */
public class EveAdminExamEditorFragment extends BaseFragment {

    public static final int MODE_CREATE_EXAM = 0;
    public static final int MODE_EDIT_EXAM = 1;
    public static final int MODE_CREATE_SUB_EXAM = 2;
    public static final int MODE_CLONE_EXAM = 3;

    private static final int MENU_SAVE = 1;

    private static final int ID_PRESETS_CARD = 100;
    private static final int ID_IDENTITY_CARD = 101;
    private static final int ID_RULES_CARD = 102;
    private static final int ID_PUBLISH_MODE = 201;
    private static final int ID_LANGUAGE_MODE = 202;
    private static final int ID_CUTOFF_MODE = 301;
    private static final int ID_CUTOFF_CARD = 302;
    private static final int ID_AUTO_GEN_SWITCH = 401;
    private static final int ID_AUTO_GEN_TIME = 402;
    private static final int ID_PROMPT_CARD = 501;
    private static final int ID_LIVE_SUMMARY_CARD = 601;

    private static final String[] NEG_PRESETS = new String[] { "0", "0.25", "1/3", "0.5", "Custom" };
    private static final String[] CUTOFF_CATS = new String[] { "General", "OBC", "SC", "ST", "EWS" };

    public static final class ExamPreset {
        public final String label;
        public final String category;
        public final int minutes;
        public final int questionCount;
        public final String negText;
        public final String language;
        public final Map<String, Double> cutoffs;

        public ExamPreset(
                String label,
                String category,
                int minutes,
                int questionCount,
                String negText,
                String language,
                Map<String, Double> cutoffs) {
            this.label = label;
            this.category = category;
            this.minutes = minutes;
            this.questionCount = questionCount;
            this.negText = negText;
            this.language = language;
            this.cutoffs = cutoffs != null ? java.util.Collections.unmodifiableMap(new LinkedHashMap<>(cutoffs)) : java.util.Collections.emptyMap();
        }
    }

    public static final java.util.List<ExamPreset> INDIAN_PRESETS;
    static {
        java.util.List<ExamPreset> list = new ArrayList<>();
        Map<String, Double> rpsc = new LinkedHashMap<>();
        rpsc.put("General", 65.0); rpsc.put("OBC", 62.0); rpsc.put("SC", 52.0); rpsc.put("ST", 48.0); rpsc.put("EWS", 60.0);
        list.add(new ExamPreset("RPSC", "RPSC", 180, 150, "1/3", "bilingual", rpsc));

        Map<String, Double> ssc = new LinkedHashMap<>();
        ssc.put("General", 72.0); ssc.put("OBC", 68.0); ssc.put("SC", 58.0); ssc.put("ST", 54.0); ssc.put("EWS", 68.0);
        list.add(new ExamPreset("SSC", "SSC", 60, 100, "0.25", "bilingual", ssc));

        Map<String, Double> upsc = new LinkedHashMap<>();
        upsc.put("General", 55.0); upsc.put("OBC", 52.0); upsc.put("SC", 45.0); upsc.put("ST", 42.0); upsc.put("EWS", 50.0);
        list.add(new ExamPreset("UPSC", "UPSC", 120, 100, "1/3", "bilingual", upsc));

        Map<String, Double> reet = new LinkedHashMap<>();
        reet.put("General", 60.0); reet.put("OBC", 55.0); reet.put("SC", 55.0); reet.put("ST", 55.0); reet.put("EWS", 55.0);
        list.add(new ExamPreset("REET", "Teaching", 150, 150, "0", "bilingual", reet));

        list.add(new ExamPreset("Quick Mock", "Practice", 20, 25, "0.25", "bilingual", null));
        INDIAN_PRESETS = java.util.Collections.unmodifiableList(list);
    }

    public static final class ExamFormValidation {
        public String nameError = "";
        public String minutesError = "";
        public String countError = "";
        public String negError = "";
        public String cutoffError = "";

        public boolean isValid() {
            return nameError.isEmpty()
                    && minutesError.isEmpty()
                    && countError.isEmpty()
                    && negError.isEmpty()
                    && cutoffError.isEmpty();
        }

        @NonNull
        public String firstSummary() {
            for (String e : new String[] { nameError, minutesError, countError, negError, cutoffError }) {
                if (!e.isEmpty()) {
                    return e;
                }
            }
            return "";
        }
    }

    public static EveAdminExamEditorFragment forCreateExam(@Nullable Runnable onSaved) {
        return new EveAdminExamEditorFragment(MODE_CREATE_EXAM, null, null, onSaved);
    }

    public static EveAdminExamEditorFragment forEditExam(
            @NonNull EveAdminModels.AdminExamItem existing,
            @Nullable Runnable onSaved) {
        return new EveAdminExamEditorFragment(MODE_EDIT_EXAM, existing, null, onSaved);
    }

    public static EveAdminExamEditorFragment forCreateSubExam(
            @NonNull EveAdminModels.AdminExamItem parentExam,
            @Nullable Runnable onCreated) {
        return new EveAdminExamEditorFragment(MODE_CREATE_SUB_EXAM, null, parentExam, onCreated);
    }

    public static EveAdminExamEditorFragment forCloneExam(
            @NonNull EveAdminModels.AdminExamItem sourceExam,
            @Nullable Runnable onCreated) {
        return new EveAdminExamEditorFragment(MODE_CLONE_EXAM, sourceExam, null, onCreated);
    }

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final int mode;
    @Nullable private final EveAdminModels.AdminExamItem existing;
    @Nullable private final EveAdminModels.AdminExamItem parentExam;
    @Nullable private final Runnable onSaved;

    private UniversalRecyclerView listView;
    @Nullable private EveAdminUiChrome.DoneButtonHandle doneButton;

    // Form cards & inputs
    @Nullable private LinearLayout presetsCard;
    @Nullable private TextView presetsHeaderView;
    private final TextView[] presetChipViews = new TextView[INDIAN_PRESETS.size()];
    private int selectedPresetIndex = -1;

    private LinearLayout identityCard;
    private OutlineTextContainerView nameOutline;
    private EditTextEmoji nameInput;
    private TextView nameErrorView;
    @Nullable private OutlineTextContainerView categoryOutline;
    @Nullable private EditTextBoldCursor categoryInput;

    private LinearLayout rulesCard;
    private OutlineTextContainerView minutesOutline;
    private EditTextBoldCursor minutesInput;
    private TextView minutesErrorView;
    private OutlineTextContainerView countOutline;
    private EditTextBoldCursor countInput;
    private TextView countErrorView;
    private TextView negLabelView;
    private final TextView[] negChipViews = new TextView[NEG_PRESETS.length];
    private OutlineTextContainerView customNegOutline;
    private EditTextBoldCursor customNegInput;
    private TextView negErrorView;

    @Nullable private LinearLayout cutoffsCard;
    private final OutlineTextContainerView[] cutoffOutlines = new OutlineTextContainerView[CUTOFF_CATS.length];
    private final EditTextBoldCursor[] cutoffInputs = new EditTextBoldCursor[CUTOFF_CATS.length];
    @Nullable private TextView cutoffErrorView;
    @Nullable private TextView cutoffSanityHintView;

    @Nullable private LinearLayout promptCard;
    @Nullable private OutlineTextContainerView promptOutline;
    @Nullable private EditTextBoldCursor promptInput;

    @Nullable private LinearLayout liveSummaryCard;
    @Nullable private TextView liveSummaryTitleView;
    @Nullable private TextView liveSummaryTextView;

    // State
    private String initialName = "";
    private String initialCategory = "SSC";
    private String initialMinutes = "60";
    private String initialCount = "25";
    private String initialNeg = "0.25";
    private String selectedNeg = "0.25";
    private boolean customNegVisible = false;
    private String initialPublishMode = "live";
    private String selectedPublishMode = "live";
    private String initialLanguage = "bilingual";
    private String selectedLanguage = "bilingual";
    private boolean initialManualCutoff = false;
    private boolean manualCutoffEnabled = false;
    private boolean initialAutoGenEnabled = false;
    private boolean autoGenEnabled = false;
    private String initialAutoGenTime = "06:00";
    private String autoGenTime = "06:00";

    private boolean saving = false;
    private boolean destroyed = false;
    private boolean autoFocusTriggered = false;

    private EveAdminExamEditorFragment(
            int mode,
            @Nullable EveAdminModels.AdminExamItem existing,
            @Nullable EveAdminModels.AdminExamItem parentExam,
            @Nullable Runnable onSaved) {
        this.mode = mode;
        this.existing = existing;
        this.parentExam = parentExam;
        this.onSaved = onSaved;
        initInitialValues();
    }

    private void initInitialValues() {
        if (mode == MODE_EDIT_EXAM && existing != null) {
            initialName = existing.examName != null ? existing.examName : "";
            initialCategory = !TextUtils.isEmpty(existing.category) ? existing.category : "SSC";
            initialMinutes = String.valueOf(existing.timeLimitMinutes > 0 ? existing.timeLimitMinutes : 60);
            initialCount = String.valueOf(existing.questionCount > 0 ? existing.questionCount : 25);
            initialNeg = !TextUtils.isEmpty(existing.negativeMarkingText) ? existing.negativeMarkingText : "0.25";
            initialPublishMode = EveAdminDialogUi.normalizePublishMode(existing.publishMode);
            String lang = !TextUtils.isEmpty(existing.aiLanguage)
                    ? existing.aiLanguage.trim().toLowerCase(Locale.US)
                    : "bilingual";
            initialLanguage = ("english".equals(lang) || "hindi".equals(lang) || "bilingual".equals(lang))
                    ? lang
                    : "bilingual";
            initialManualCutoff = !existing.cutoffs.isEmpty();
            initialAutoGenEnabled = existing.autoGenerationEnabled;
            initialAutoGenTime = !TextUtils.isEmpty(existing.autoGenTime) ? existing.autoGenTime : "06:00";
        } else if (mode == MODE_CLONE_EXAM && existing != null) {
            String baseName = existing.examName != null ? existing.examName.trim() : "Exam";
            initialName = baseName.isEmpty() ? "Exam (Copy)" : (baseName + " (Copy)");
            initialCategory = !TextUtils.isEmpty(existing.category) ? existing.category : "SSC";
            initialMinutes = String.valueOf(existing.timeLimitMinutes > 0 ? existing.timeLimitMinutes : 60);
            initialCount = String.valueOf(existing.questionCount > 0 ? existing.questionCount : 25);
            initialNeg = !TextUtils.isEmpty(existing.negativeMarkingText) ? existing.negativeMarkingText : "0.25";
            String normMode = EveAdminDialogUi.normalizePublishMode(existing.publishMode);
            initialPublishMode = "archived".equals(normMode) ? "draft" : normMode;
            initialLanguage = "bilingual";
            initialManualCutoff = !existing.cutoffs.isEmpty();
            initialAutoGenEnabled = false;
            initialAutoGenTime = !TextUtils.isEmpty(existing.autoGenTime) ? existing.autoGenTime : "06:00";
        } else if (mode == MODE_CREATE_SUB_EXAM && parentExam != null) {
            initialName = "";
            initialCategory = !TextUtils.isEmpty(parentExam.category) ? parentExam.category : "SSC";
            initialMinutes = String.valueOf(parentExam.timeLimitMinutes > 0 ? parentExam.timeLimitMinutes : 60);
            initialCount = String.valueOf(parentExam.questionCount > 0 ? parentExam.questionCount : 25);
            initialNeg = !TextUtils.isEmpty(parentExam.negativeMarkingText) ? parentExam.negativeMarkingText : "0.25";
            initialPublishMode = "live";
            initialLanguage = !TextUtils.isEmpty(parentExam.aiLanguage) ? parentExam.aiLanguage : "bilingual";
        } else {
            initialName = "";
            initialCategory = "SSC";
            initialMinutes = "60";
            initialCount = "25";
            initialNeg = "0.25";
            initialPublishMode = "live";
            initialLanguage = "bilingual";
        }
        selectedNeg = initialNeg;
        customNegVisible = !isPresetNegValue(initialNeg);
        selectedPublishMode = initialPublishMode;
        selectedLanguage = initialLanguage;
        manualCutoffEnabled = initialManualCutoff;
        autoGenEnabled = initialAutoGenEnabled;
        autoGenTime = initialAutoGenTime;
    }

    private static boolean isPresetNegValue(@Nullable String val) {
        return "0".equals(val) || "0.25".equals(val) || "1/3".equals(val) || "0.5".equals(val);
    }

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        if ((mode == MODE_EDIT_EXAM || mode == MODE_CLONE_EXAM) && existing == null) {
            return false;
        }
        if (mode == MODE_CREATE_SUB_EXAM && parentExam == null) {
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
    public boolean onBackPressed(boolean invoked) {
        if (saving) {
            return false;
        }
        if (nameInput != null && nameInput.isPopupShowing()) {
            if (invoked) {
                nameInput.hidePopup(true);
            }
            return false;
        }
        if (hasUnsavedChanges()) {
            if (invoked) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        autoFocusTriggered = false;
        setHasOwnBackground(true);
        Theme.ResourcesProvider rp = getResourceProvider();

        String title;
        String subtitle;
        if (mode == MODE_EDIT_EXAM && existing != null) {
            title = "Edit Exam";
            subtitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(existing.examName);
        } else if (mode == MODE_CLONE_EXAM && existing != null) {
            title = "Clone Exam";
            subtitle = "From " + EveAnimatedEmojiHelper.stripMarkupToPlainText(existing.examName);
        } else if (mode == MODE_CREATE_SUB_EXAM && parentExam != null) {
            title = "New Sub-Exam";
            subtitle = "Under " + EveAnimatedEmojiHelper.stripMarkupToPlainText(parentExam.examName);
        } else {
            title = "New Exam";
            subtitle = "Exam setup & marking";
        }

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                title,
                subtitle,
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (saving) return;
                            if (hasUnsavedChanges()) {
                                EveAdminUiChrome.showDiscardChangesDialog(
                                        EveAdminExamEditorFragment.this,
                                        EveAdminExamEditorFragment.this::finishFragment);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_SAVE) {
                            saveExam();
                        }
                    }
                },
                this::updateEditorColors
        );
        listView = chrome.listView;

        if (mode == MODE_CREATE_EXAM) {
            buildPresetsCard(context, rp);
        }
        buildIdentityCard(context, chrome.rootView, rp);
        buildRulesCard(context, rp);
        if (mode != MODE_CREATE_SUB_EXAM) {
            buildCutoffsCard(context, rp);
        }
        if (mode != MODE_EDIT_EXAM) {
            buildPromptCard(context, rp);
        }
        buildLiveSummaryCard(context, rp);

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            doneButton = EveAdminUiChrome.attachDoneButton(
                    menu, MENU_SAVE, context, rp, mode == MODE_EDIT_EXAM ? "Save" : (mode == MODE_CLONE_EXAM ? "Clone" : "Create"));
            syncDoneButtonState();
        }
        refreshLiveSummary();
        refreshCutoffSanityHint();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(false);
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        if (isOpen && !backward && !autoFocusTriggered && nameInput != null && nameInput.getEditText() != null) {
            autoFocusTriggered = true;
            EditTextBoldCursor et = nameInput.getEditText();
            et.requestFocus();
            et.setSelection(et.length());
            if (getParentActivity() != null) {
                AndroidUtilities.showKeyboard(et);
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (nameInput != null) {
            nameInput.onResume();
        }
    }

    @Override
    public void onPause() {
        if (nameInput != null) {
            nameInput.onPause();
        }
        if (fragmentView != null) {
            AndroidUtilities.hideKeyboard(fragmentView);
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (nameInput != null) {
            nameInput.onDestroy();
        }
        super.onFragmentDestroy();
    }

    private void buildPresetsCard(Context context, Theme.ResourcesProvider rp) {
        presetsCard = new LinearLayout(context);
        presetsCard.setOrientation(LinearLayout.VERTICAL);
        presetsCard.setPadding(dp(16), dp(12), dp(16), dp(12));

        presetsHeaderView = new TextView(context);
        presetsHeaderView.setText("1-Tap Indian Exam Presets");
        presetsHeaderView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        presetsHeaderView.setTypeface(AndroidUtilities.bold());
        presetsCard.addView(presetsHeaderView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < INDIAN_PRESETS.size(); i++) {
            final int idx = i;
            ExamPreset preset = INDIAN_PRESETS.get(i);
            TextView chip = new TextView(context);
            chip.setText(preset.label);
            chip.setSingleLine(true);
            chip.setMaxLines(1);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(13), dp(8), dp(13), dp(8));
            chip.setOnClickListener(v -> applyPreset(idx));
            presetChipViews[i] = chip;
            row.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, i == INDIAN_PRESETS.size() - 1 ? 0 : 8, 0));
        }
        scroll.addView(row);
        presetsCard.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        updatePresetChipStyles(rp);
    }

    public void applyPreset(int presetIndex) {
        if (presetIndex < 0 || presetIndex >= INDIAN_PRESETS.size()) {
            return;
        }
        ExamPreset preset = INDIAN_PRESETS.get(presetIndex);
        selectedPresetIndex = presetIndex;
        if (categoryInput != null) {
            categoryInput.setText(preset.category);
        }
        if (minutesInput != null) {
            minutesInput.setText(String.valueOf(preset.minutes));
        }
        if (countInput != null) {
            countInput.setText(String.valueOf(preset.questionCount));
        }
        if (isPresetNegValue(preset.negText)) {
            customNegVisible = false;
            selectedNeg = preset.negText;
            if (customNegOutline != null) customNegOutline.setVisibility(View.GONE);
        } else {
            customNegVisible = true;
            if (customNegOutline != null) customNegOutline.setVisibility(View.VISIBLE);
            if (customNegInput != null) customNegInput.setText(preset.negText);
        }
        selectedLanguage = preset.language;
        if (promptInput != null) {
            promptInput.setText("");
        }
        if (preset.cutoffs.isEmpty()) {
            manualCutoffEnabled = false;
            for (EditTextBoldCursor et : cutoffInputs) {
                if (et != null) et.setText("");
            }
        } else {
            manualCutoffEnabled = true;
            for (int i = 0; i < CUTOFF_CATS.length; i++) {
                Double val = preset.cutoffs.get(CUTOFF_CATS[i]);
                if (cutoffInputs[i] != null) {
                    cutoffInputs[i].setText(val != null ? formatNumericCompact(val) : "");
                }
            }
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        updatePresetChipStyles(rp);
        updateNegChipStyles(rp);
        clearCutoffErrors();
        refreshCutoffSanityHint();
        refreshLiveSummary();
        updateList();
        if (BulletinFactory.canShowBulletin(this)) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.contact_check, "Applied " + preset.label + " preset").show();
        }
    }

    private static String formatNumericCompact(double val) {
        if (Math.abs(val - Math.rint(val)) < 1e-6) {
            return String.valueOf((long) Math.rint(val));
        }
        return String.valueOf(val);
    }

    private void buildIdentityCard(
            Context context,
            SizeNotifierFrameLayout emojiParent,
            Theme.ResourcesProvider rp) {
        identityCard = new LinearLayout(context);
        identityCard.setOrientation(LinearLayout.VERTICAL);
        identityCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        String nameLabel = mode == MODE_CREATE_SUB_EXAM ? "Sub-Exam Name" : "Exam Name";
        String nameHint = mode == MODE_CREATE_SUB_EXAM ? "e.g. Tier 1 Maths" : "e.g. SSC CGL Tier 1";
        nameOutline = new OutlineTextContainerView(context, rp);
        nameOutline.setText(nameLabel);
        nameInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                context, emojiParent, this, nameHint, initialName, false, EditTextEmoji.STYLE_FRAGMENT, rp);
        EditTextBoldCursor innerName = nameInput.getEditText();
        if (innerName != null) {
            innerName.setPadding(dp(4), dp(8), dp(4), dp(8));
            innerName.setOnFocusChangeListener((v, hasFocus) -> nameOutline.animateSelection(hasFocus ? 1f : 0f));
            innerName.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    clearNameError();
                    syncDoneButtonState();
                }
            });
            nameOutline.attachEditText(innerName);
        }
        nameOutline.addView(nameInput, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 12, 4, 8, 4));
        nameOutline.animateSelection(false, true, false);
        identityCard.addView(nameOutline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        nameErrorView = makeErrorLabel(context, rp);
        identityCard.addView(nameErrorView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 6));

        if (mode != MODE_CREATE_SUB_EXAM) {
            categoryOutline = new OutlineTextContainerView(context, rp);
            categoryOutline.setText("Category (SSC, UPSC, Banking, Railways)");
            categoryInput = createOutlinedEditText(
                    context, categoryOutline, initialCategory, "e.g. SSC",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, rp);
            categoryInput.addTextChangedListener(clearErrorWatcher(this::refreshLiveSummary));
            identityCard.addView(categoryOutline, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
        }
    }

    private void buildRulesCard(Context context, Theme.ResourcesProvider rp) {
        rulesCard = new LinearLayout(context);
        rulesCard.setOrientation(LinearLayout.VERTICAL);
        rulesCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        minutesOutline = new OutlineTextContainerView(context, rp);
        minutesOutline.setText("Time Limit (minutes, 1–600)");
        minutesInput = createOutlinedEditText(
                context, minutesOutline, initialMinutes, "60", InputType.TYPE_CLASS_NUMBER, rp);
        minutesInput.addTextChangedListener(clearErrorWatcher(() -> {
            setFieldError(minutesOutline, minutesErrorView, "");
            refreshLiveSummary();
        }));
        rulesCard.addView(minutesOutline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));
        minutesErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(minutesErrorView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 8));

        countOutline = new OutlineTextContainerView(context, rp);
        countOutline.setText("Questions Per Test (1–200)");
        countInput = createOutlinedEditText(
                context, countOutline, initialCount, "25", InputType.TYPE_CLASS_NUMBER, rp);
        countInput.addTextChangedListener(clearErrorWatcher(() -> {
            setFieldError(countOutline, countErrorView, "");
            refreshLiveSummary();
        }));
        rulesCard.addView(countOutline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));
        countErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(countErrorView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 10));

        negLabelView = new TextView(context);
        negLabelView.setText("Negative Marking");
        negLabelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        negLabelView.setTypeface(AndroidUtilities.bold());
        rulesCard.addView(negLabelView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 0, 0, 6));

        HorizontalScrollView negScroll = new HorizontalScrollView(context);
        negScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(context);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < NEG_PRESETS.length; i++) {
            final String preset = NEG_PRESETS[i];
            TextView chip = new TextView(context);
            chip.setText(preset);
            chip.setSingleLine(true);
            chip.setMaxLines(1);
            chip.setMinWidth(dp(48));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(12), dp(8), dp(12), dp(8));
            chip.setOnClickListener(v -> {
                if ("Custom".equals(preset)) {
                    customNegVisible = true;
                    customNegOutline.setVisibility(View.VISIBLE);
                    customNegInput.requestFocus();
                } else {
                    customNegVisible = false;
                    customNegOutline.setVisibility(View.GONE);
                    selectedNeg = preset;
                }
                setFieldError(customNegOutline, negErrorView, "");
                updateNegChipStyles(rp);
                refreshLiveSummary();
            });
            negChipViews[i] = chip;
            chipsRow.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, i == NEG_PRESETS.length - 1 ? 0 : 6, 0));
        }
        negScroll.addView(chipsRow);
        rulesCard.addView(negScroll, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        customNegOutline = new OutlineTextContainerView(context, rp);
        customNegOutline.setText("Custom Negative Mark (e.g. 1/4)");
        customNegInput = createOutlinedEditText(
                context, customNegOutline, customNegVisible ? initialNeg : "", "e.g. 0.33 or 1/4",
                InputType.TYPE_CLASS_TEXT, rp);
        customNegInput.addTextChangedListener(clearErrorWatcher(() -> {
            setFieldError(customNegOutline, negErrorView, "");
            refreshLiveSummary();
        }));
        customNegOutline.setVisibility(customNegVisible ? View.VISIBLE : View.GONE);
        rulesCard.addView(customNegOutline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));

        negErrorView = makeErrorLabel(context, rp);
        rulesCard.addView(negErrorView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 0, 4, 0));

        updateNegChipStyles(rp);
    }

    private void buildCutoffsCard(Context context, Theme.ResourcesProvider rp) {
        cutoffsCard = new LinearLayout(context);
        cutoffsCard.setOrientation(LinearLayout.VERTICAL);
        cutoffsCard.setPadding(dp(16), dp(10), dp(16), dp(14));
        for (int i = 0; i < CUTOFF_CATS.length; i++) {
            OutlineTextContainerView outline = new OutlineTextContainerView(context, rp);
            outline.setText(CUTOFF_CATS[i] + " Override Score");
            Double existingVal = existing != null ? existing.getCutoffForCategory(CUTOFF_CATS[i]) : null;
            String valStr = existingVal != null ? String.valueOf(existingVal) : "";
            EditTextBoldCursor et = createOutlinedEditText(
                    context, outline, valStr, "Optional",
                    InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, rp);
            et.addTextChangedListener(clearErrorWatcher(() -> {
                clearCutoffErrors();
                refreshCutoffSanityHint();
            }));
            cutoffOutlines[i] = outline;
            cutoffInputs[i] = et;
            cutoffsCard.addView(outline, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, i == 0 ? 0 : 8, 0, 0));
        }
        cutoffErrorView = makeErrorLabel(context, rp);
        cutoffsCard.addView(cutoffErrorView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 4, 4, 0));

        cutoffSanityHintView = new TextView(context);
        cutoffSanityHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        cutoffSanityHintView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));
        cutoffSanityHintView.setVisibility(View.GONE);
        cutoffsCard.addView(cutoffSanityHintView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 4, 6, 4, 0));
    }

    private void buildLiveSummaryCard(Context context, Theme.ResourcesProvider rp) {
        liveSummaryCard = new LinearLayout(context);
        liveSummaryCard.setOrientation(LinearLayout.VERTICAL);
        liveSummaryCard.setPadding(dp(16), dp(12), dp(16), dp(14));

        liveSummaryTitleView = new TextView(context);
        liveSummaryTitleView.setText("Live Rule Summary");
        liveSummaryTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        liveSummaryTitleView.setTypeface(AndroidUtilities.bold());
        liveSummaryCard.addView(liveSummaryTitleView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        liveSummaryTextView = new TextView(context);
        liveSummaryTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        liveSummaryTextView.setTypeface(AndroidUtilities.bold());
        liveSummaryCard.addView(liveSummaryTextView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        updateLiveSummaryColors(rp);
    }

    private void buildPromptCard(Context context, Theme.ResourcesProvider rp) {
        promptCard = new LinearLayout(context);
        promptCard.setOrientation(LinearLayout.VERTICAL);
        promptCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        promptOutline = new OutlineTextContainerView(context, rp);
        promptOutline.setText("AI Generation Prompt Notes (Optional)");
        promptInput = createOutlinedEditText(
                context, promptOutline, "", "Syllabus focus, pattern, or difficulty hints...",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, rp);
        promptInput.setSingleLine(false);
        promptInput.setMinLines(3);
        promptInput.setMaxLines(6);
        promptInput.setGravity(Gravity.TOP | Gravity.START);
        promptCard.addView(promptOutline, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private static EditTextBoldCursor createOutlinedEditText(
            Context context,
            OutlineTextContainerView outline,
            String initialValue,
            String hint,
            int inputType,
            Theme.ResourcesProvider rp) {
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setInputType(inputType);
        et.setHint(hint);
        et.setText(initialValue != null ? initialValue : "");
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        et.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp));
        et.setCursorSize(dp(20));
        et.setCursorWidth(1.5f);
        et.setBackground(null);
        et.setPadding(dp(16), dp(14), dp(16), dp(12));
        et.setOnFocusChangeListener((v, hasFocus) -> outline.animateSelection(hasFocus ? 1f : 0f));
        outline.attachEditText(et);
        outline.addView(et, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        outline.animateSelection(false, true, false);
        return et;
    }

    private static TextView makeErrorLabel(Context context, Theme.ResourcesProvider rp) {
        TextView tv = new TextView(context);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        tv.setTextColor(Theme.getColor(Theme.key_text_RedRegular, rp));
        tv.setVisibility(View.GONE);
        return tv;
    }

    private static TextWatcher clearErrorWatcher(Runnable action) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                action.run();
            }
        };
    }

    private void clearNameError() {
        setFieldError(nameOutline, nameErrorView, "");
    }

    private void clearCutoffErrors() {
        for (OutlineTextContainerView o : cutoffOutlines) {
            if (o != null) o.animateError(0f);
        }
        if (cutoffErrorView != null) {
            cutoffErrorView.setVisibility(View.GONE);
        }
    }

    private static void setFieldError(
            @Nullable OutlineTextContainerView outline,
            @Nullable TextView errorView,
            @Nullable String message) {
        boolean hasErr = !TextUtils.isEmpty(message);
        if (outline != null) {
            outline.animateError(hasErr ? 1f : 0f);
        }
        if (errorView != null) {
            errorView.setText(hasErr ? message : "");
            errorView.setVisibility(hasErr ? View.VISIBLE : View.GONE);
        }
    }

    private void updatePresetChipStyles(Theme.ResourcesProvider rp) {
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        for (int i = 0; i < presetChipViews.length; i++) {
            TextView chip = presetChipViews[i];
            if (chip == null) continue;
            boolean active = i == selectedPresetIndex;
            chip.setTextColor(active ? accent : black);
            chip.setBackground(Theme.createRoundRectDrawable(
                    dp(8), active ? Theme.multAlpha(accent, 0.16f) : gray));
        }
    }

    private void updateLiveSummaryColors(Theme.ResourcesProvider rp) {
        if (liveSummaryTitleView != null) {
            liveSummaryTitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        }
        if (liveSummaryTextView != null) {
            liveSummaryTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        }
    }

    private void refreshCutoffSanityHint() {
        if (cutoffSanityHintView == null) return;
        if (!manualCutoffEnabled) {
            cutoffSanityHintView.setVisibility(View.GONE);
            return;
        }
        String[] rawCutoffs = new String[CUTOFF_CATS.length];
        for (int i = 0; i < CUTOFF_CATS.length; i++) {
            rawCutoffs[i] = cutoffInputs[i] != null ? textOr(cutoffInputs[i], "") : "";
        }
        String hint = buildCutoffSanityHint(CUTOFF_CATS, rawCutoffs);
        cutoffSanityHintView.setText(hint);
        cutoffSanityHintView.setVisibility(hint.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void refreshLiveSummary() {
        if (liveSummaryTextView == null) return;
        int qCount = parseBoundedPositive(textOr(countInput, initialCount), 25);
        int mins = parseBoundedPositive(textOr(minutesInput, initialMinutes), 60);
        String neg = customNegVisible ? textOr(customNegInput, "0") : selectedNeg;
        liveSummaryTextView.setText(formatLiveRuleSummary(qCount, mins, neg, selectedLanguage, selectedPublishMode));
    }

    private static int parseBoundedPositive(@Nullable String raw, int fallback) {
        try {
            int val = Integer.parseInt(raw != null ? raw.trim() : "");
            return val > 0 ? val : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    @NonNull
    public static String buildCutoffSanityHint(@Nullable String[] categories, @Nullable String[] rawValues) {
        if (categories == null || rawValues == null) return "";
        Double gen = null;
        Double sc = null;
        Double st = null;
        int len = Math.min(categories.length, rawValues.length);
        for (int i = 0; i < len; i++) {
            String raw = rawValues[i] != null ? rawValues[i].trim() : "";
            if (raw.isEmpty()) continue;
            try {
                double d = Double.parseDouble(raw);
                if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0) continue;
                String cat = categories[i];
                if (d > 100.0) {
                    return "Hint: " + cat + " cutoff (" + formatNumericCompact(d) + ") is > 100 — verify if using marks instead of %.";
                }
                if ("General".equalsIgnoreCase(cat)) gen = d;
                else if ("SC".equalsIgnoreCase(cat)) sc = d;
                else if ("ST".equalsIgnoreCase(cat)) st = d;
            } catch (NumberFormatException ignored) {
            }
        }
        if (gen != null && ((sc != null && gen < sc) || (st != null && gen < st))) {
            return "Hint: General cutoff is lower than SC/ST cutoff — double check before saving.";
        }
        return "";
    }

    @NonNull
    public static String formatLiveRuleSummary(
            int qCount,
            int minutes,
            @Nullable String negRaw,
            @Nullable String language,
            @Nullable String publishMode) {
        String cleanNeg = negRaw != null ? negRaw.trim() : "0";
        String negLabel = (cleanNeg.isEmpty() || "0".equals(cleanNeg) || "0.0".equals(cleanNeg))
                ? "0 neg"
                : ("-" + cleanNeg + " neg");
        String cleanLang = language != null ? language.trim().toLowerCase(Locale.US) : "";
        String langLabel = "hindi".equals(cleanLang) ? "Hindi" : ("english".equals(cleanLang) ? "English" : "Bilingual");
        String modeLabel = EveAdminDialogUi.formatPublishModeLabel(publishMode);
        return String.format(Locale.US, "%d Qs \u2022 %d min \u2022 %s \u2022 %s \u2022 %s",
                Math.max(1, qCount), Math.max(1, minutes), negLabel, langLabel, modeLabel);
    }

    private void updateNegChipStyles(Theme.ResourcesProvider rp) {
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        for (int i = 0; i < NEG_PRESETS.length; i++) {
            TextView chip = negChipViews[i];
            if (chip == null) continue;
            String p = NEG_PRESETS[i];
            boolean active = ("Custom".equals(p) && customNegVisible)
                    || (!"Custom".equals(p) && !customNegVisible && p.equals(selectedNeg));
            chip.setTextColor(active ? accent : black);
            chip.setBackground(Theme.createRoundRectDrawable(
                    dp(8), active ? Theme.multAlpha(accent, 0.16f) : gray));
        }
    }

    private void updateEditorColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        for (OutlineTextContainerView o : new OutlineTextContainerView[] {
                nameOutline, categoryOutline, minutesOutline, countOutline, customNegOutline, promptOutline
        }) {
            if (o != null) o.updateColor();
        }
        for (OutlineTextContainerView o : cutoffOutlines) {
            if (o != null) o.updateColor();
        }
        if (presetsHeaderView != null) {
            presetsHeaderView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        }
        if (negLabelView != null) {
            negLabelView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        }
        if (cutoffSanityHintView != null) {
            cutoffSanityHintView.setTextColor(Theme.getColor(Theme.key_color_orange, rp));
        }
        updatePresetChipStyles(rp);
        updateNegChipStyles(rp);
        updateLiveSummaryColors(rp);
        if (doneButton != null) {
            doneButton.updateColors(rp);
        }
    }

    private void syncDoneButtonState() {
        if (doneButton != null && nameInput != null) {
            boolean nonEmpty = !EveAnimatedEmojiHelper.encode(nameInput.getText()).trim().isEmpty();
            doneButton.setReady(nonEmpty);
        }
    }

    private boolean hasUnsavedChanges() {
        if (nameInput == null) {
            return false;
        }
        String curName = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
        String curCat = categoryInput != null ? textOr(categoryInput, initialCategory) : initialCategory;
        String curMin = textOr(minutesInput, "");
        String curCount = textOr(countInput, "");
        String curNeg = customNegVisible ? textOr(customNegInput, "") : selectedNeg;
        String curPrompt = promptInput != null ? textOr(promptInput, "") : "";
        return !TextUtils.equals(curName, initialName.trim())
                || !TextUtils.equals(curCat, initialCategory)
                || !TextUtils.equals(curMin, initialMinutes)
                || !TextUtils.equals(curCount, initialCount)
                || !TextUtils.equals(curNeg, initialNeg)
                || !TextUtils.equals(selectedPublishMode, initialPublishMode)
                || !TextUtils.equals(selectedLanguage, initialLanguage)
                || manualCutoffEnabled != initialManualCutoff
                || autoGenEnabled != initialAutoGenEnabled
                || !TextUtils.equals(autoGenTime, initialAutoGenTime)
                || !curPrompt.isEmpty();
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (mode == MODE_CREATE_EXAM && presetsCard != null) {
            items.add(UItem.asCustom(ID_PRESETS_CARD, presetsCard));
            items.add(UItem.asShadow(null));
        }

        items.add(UItem.asHeader(mode == MODE_CREATE_SUB_EXAM ? "Sub-Exam Identity" : "Exam Identity"));
        if (identityCard != null) {
            items.add(UItem.asCustom(ID_IDENTITY_CARD, identityCard));
        }
        items.add(UItem.asShadow(mode == MODE_CREATE_SUB_EXAM
                ? "Sub-exams inherit category and default language from their parent exam."
                : "Supports Telegram emojis inside the exam title."));

        items.add(UItem.asHeader("Timing & Negative Marking"));
        if (rulesCard != null) {
            items.add(UItem.asCustom(ID_RULES_CARD, rulesCard));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Visibility & Paper Language"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PUBLISH_MODE,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_folders,
                "Publish Mode",
                "Controls visibility in the student exam catalog",
                EveAdminDialogUi.formatPublishModeLabel(selectedPublishMode)));
        if (mode != MODE_CREATE_SUB_EXAM) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_LANGUAGE_MODE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_translate,
                    "Default Paper Language",
                    "Used by AI test generator & student pre-test selector",
                    formatLanguagePickerLabel(selectedLanguage)));
        }
        items.add(UItem.asShadow(null));

        if (mode != MODE_CREATE_SUB_EXAM) {
            items.add(UItem.asHeader("Cutoff & Daily Auto-Generation"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CUTOFF_MODE,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_stats,
                    "Cutoff Mode",
                    manualCutoffEnabled ? "Using manual score overrides" : "Computed automatically from student scores",
                    manualCutoffEnabled ? "Manual" : "Auto"));
            if (manualCutoffEnabled && cutoffsCard != null) {
                items.add(UItem.asCustom(ID_CUTOFF_CARD, cutoffsCard));
            }
            items.add(UItem.asButtonCheck(
                    ID_AUTO_GEN_SWITCH,
                    "Daily Auto-Generation",
                    autoGenEnabled ? ("Scheduled daily at " + autoGenTime + " IST") : "Off • Tap switch to enable")
                    .setChecked(autoGenEnabled));
            if (autoGenEnabled) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_AUTO_GEN_TIME,
                        IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                        R.drawable.msg_calendar2,
                        "Daily Generation Time",
                        "Server triggers generation daily (IST)",
                        autoGenTime + " IST"));
            }
            items.add(UItem.asShadow(null));
        }

        if (mode != MODE_EDIT_EXAM && promptCard != null) {
            items.add(UItem.asHeader("AI Generation Notes"));
            items.add(UItem.asCustom(ID_PROMPT_CARD, promptCard));
            items.add(UItem.asShadow("Optional prompt context passed when generating mock tests for this exam."));
        }

        if (liveSummaryCard != null) {
            items.add(UItem.asCustom(ID_LIVE_SUMMARY_CARD, liveSummaryCard));
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || saving) {
            return;
        }
        if (item.id == ID_PUBLISH_MODE) {
            openPublishModePicker();
        } else if (item.id == ID_LANGUAGE_MODE) {
            openLanguagePicker();
        } else if (item.id == ID_CUTOFF_MODE) {
            openCutoffModePicker();
        } else if (item.id == ID_AUTO_GEN_SWITCH) {
            autoGenEnabled = !autoGenEnabled;
            updateList();
        } else if (item.id == ID_AUTO_GEN_TIME) {
            openTimePicker();
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void openPublishModePicker() {
        final String[] modeLabels = mode == MODE_CREATE_SUB_EXAM
                ? new String[] { "Live", "Paused", "Inherit" }
                : new String[] { "Inherit", "Live", "Paused", "Draft", "Archived" };
        final String[] modeValues = mode == MODE_CREATE_SUB_EXAM
                ? new String[] { "live", "paused", "inherit" }
                : new String[] { "inherit", "live", "paused", "draft", "archived" };
        final int[] icons = mode == MODE_CREATE_SUB_EXAM
                ? new int[] { R.drawable.msg_select, R.drawable.msg_block, R.drawable.msg_folders }
                : new int[] { R.drawable.msg_folders, R.drawable.msg_select, R.drawable.msg_block, R.drawable.msg_edit, R.drawable.msg_archive };
        CharSequence[] displayLabels = new CharSequence[modeLabels.length];
        for (int i = 0; i < modeValues.length; i++) {
            displayLabels[i] = (modeValues[i].equals(selectedPublishMode) ? "\u2713 " : "") + modeLabels[i];
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Select Publish Mode",
                displayLabels,
                icons,
                which -> {
                    selectedPublishMode = modeValues[which];
                    refreshLiveSummary();
                    updateList();
                });
    }

    private void openLanguagePicker() {
        final String[] langLabels = new String[] { "Bilingual (EN + HI)", "English Only", "Hindi Only" };
        final String[] langValues = new String[] { "bilingual", "english", "hindi" };
        final int[] langIcons = new int[] { R.drawable.msg_translate, R.drawable.msg_info, R.drawable.msg_edit };
        CharSequence[] displayLangs = new CharSequence[langLabels.length];
        for (int i = 0; i < langValues.length; i++) {
            displayLangs[i] = (langValues[i].equals(selectedLanguage) ? "\u2713 " : "") + langLabels[i];
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Default Paper Language",
                displayLangs,
                langIcons,
                which -> {
                    selectedLanguage = langValues[which];
                    refreshLiveSummary();
                    updateList();
                });
    }

    private void openCutoffModePicker() {
        CharSequence[] labels = new CharSequence[] {
                (!manualCutoffEnabled ? "\u2713 " : "") + "Auto (From Student Scores)",
                (manualCutoffEnabled ? "\u2713 " : "") + "Manual Override"
        };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Select Cutoff Mode",
                labels,
                new int[] { R.drawable.msg_stats, R.drawable.msg_edit },
                which -> {
                    manualCutoffEnabled = which == 1;
                    clearCutoffErrors();
                    refreshCutoffSanityHint();
                    updateList();
                });
    }

    private void openTimePicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        int hour = 6;
        int min = 0;
        try {
            String[] parts = autoGenTime.split(":");
            if (parts.length >= 2) {
                hour = Math.max(0, Math.min(23, Integer.parseInt(parts[0].trim())));
                min = Math.max(0, Math.min(59, Integer.parseInt(parts[1].trim())));
            }
        } catch (Throwable ignored) {
        }
        new android.app.TimePickerDialog(act, (view, h, m) -> {
            autoGenTime = String.format(Locale.US, "%02d:%02d", h, m);
            updateList();
        }, hour, min, true).show();
    }

    public boolean saveExam() {
        if (saving || nameInput == null) {
            return false;
        }
        String name = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
        String minutesRaw = textOr(minutesInput, "");
        String countRaw = textOr(countInput, "");
        String negRaw = customNegVisible ? textOr(customNegInput, "") : selectedNeg;
        String[] rawCutoffs = new String[CUTOFF_CATS.length];
        for (int i = 0; i < CUTOFF_CATS.length; i++) {
            rawCutoffs[i] = cutoffInputs[i] != null ? textOr(cutoffInputs[i], "") : "";
        }

        ExamFormValidation validation = validateExamForm(
                name,
                minutesRaw,
                countRaw,
                customNegVisible,
                negRaw,
                manualCutoffEnabled,
                rawCutoffs);

        setFieldError(nameOutline, nameErrorView, validation.nameError);
        setFieldError(minutesOutline, minutesErrorView, validation.minutesError);
        setFieldError(countOutline, countErrorView, validation.countError);
        setFieldError(customNegOutline, negErrorView, validation.negError);
        if (!validation.cutoffError.isEmpty() && cutoffErrorView != null) {
            cutoffErrorView.setText(validation.cutoffError);
            cutoffErrorView.setVisibility(View.VISIBLE);
        }

        if (!validation.isValid()) {
            if (BulletinFactory.canShowBulletin(this)) {
                BulletinFactory.of(this).createErrorBulletin(validation.firstSummary()).show();
            }
            return false;
        }

        int minutes = Integer.parseInt(minutesRaw);
        int qCount = Integer.parseInt(countRaw);
        String neg = negRaw.isEmpty() ? "0" : negRaw;
        String category = categoryInput != null ? textOr(categoryInput, "General") : initialCategory;
        String prompt = promptInput != null ? textOr(promptInput, "") : "";
        Map<String, Double> cutoffsMap = buildCutoffOverrideMap(manualCutoffEnabled, CUTOFF_CATS, rawCutoffs);

        saving = true;
        if (doneButton != null) {
            doneButton.setLoading(true);
        }
        if (fragmentView != null) {
            AndroidUtilities.hideKeyboard(fragmentView);
        }

        if (mode == MODE_CREATE_SUB_EXAM && parentExam != null) {
            EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem> cb =
                    new EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem>() {
                        @Override
                        public void onSuccess(EveAdminModels.AdminExamItem createdItem) {
                            if (destroyed) return;
                            saving = false;
                            if (doneButton != null) doneButton.setLoading(false);
                            repo.invalidateCache();
                            if (onSaved != null) onSaved.run();
                            if (createdItem != null) {
                                if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                    BulletinFactory.of(EveAdminExamEditorFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check,
                                                    "Sub-exam created! Tap its avatar to customize photo.").show();
                                }
                                EveAdminUiChrome.safePresentFragment(
                                        EveAdminExamEditorFragment.this,
                                        new EveAdminExamDetailFragment(createdItem, null, onSaved),
                                        true);
                            } else {
                                EveAdminUiChrome.safeFinishWithBulletin(
                                        EveAdminExamEditorFragment.this, "Sub-exam created.");
                            }
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            saving = false;
                            if (doneButton != null) doneButton.setLoading(false);
                            String err = !TextUtils.isEmpty(message) ? message : "Failed to create sub-exam.";
                            if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(err).show();
                            }
                        }
                    };
            repo.runWithAdminToken(cb, token -> {
                String subLang = !TextUtils.isEmpty(parentExam.aiLanguage) ? parentExam.aiLanguage : "bilingual";
                String newId = repo.createExamWithParent(
                        token, name, parentExam.category, minutes, qCount, "Test 1",
                        neg, selectedPublishMode, prompt, parentExam.id, subLang);
                EveAdminModels.AdminExamItem item = !newId.isEmpty()
                        ? new EveAdminModels.AdminExamItem(
                                newId, name, parentExam.category, minutes, qCount, "Test 1",
                                neg, selectedPublishMode, prompt, parentExam.id, "", "", "", "", "", -1)
                        : null;
                repo.postSuccess(cb, item);
            });
        } else {
            EveAdminRepository.ResultCallback<String> cb =
                    new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            if (destroyed) return;
                            saving = false;
                            if (doneButton != null) doneButton.setLoading(false);
                            repo.invalidateCache();
                            if (onSaved != null) onSaved.run();
                            EveAdminUiChrome.safeFinishWithBulletin(
                                    EveAdminExamEditorFragment.this,
                                    !TextUtils.isEmpty(msg) ? msg : "Exam saved.");
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            saving = false;
                            if (doneButton != null) doneButton.setLoading(false);
                            String err = !TextUtils.isEmpty(message) ? message : "Failed to save exam.";
                            if (BulletinFactory.canShowBulletin(EveAdminExamEditorFragment.this)) {
                                BulletinFactory.of(EveAdminExamEditorFragment.this).createErrorBulletin(err).show();
                            }
                        }
                    };
            repo.runWithAdminToken(cb, token -> {
                if (mode != MODE_EDIT_EXAM) {
                    String cloneParentId = (mode == MODE_CLONE_EXAM && existing != null) ? existing.parentExamId.trim() : "";
                    String id = !cloneParentId.isEmpty()
                            ? repo.createExamWithParent(
                                    token, name, category, minutes, qCount, "Mock 1",
                                    neg, selectedPublishMode, prompt, cloneParentId, selectedLanguage)
                            : repo.createExam(
                                    token, name, category, minutes, qCount, "Mock 1",
                                    neg, selectedPublishMode, prompt, selectedLanguage);
                    if (!cutoffsMap.isEmpty() || autoGenEnabled || !"00:00".equals(autoGenTime)) {
                        repo.updateExamSettings(
                                token, id, name, category, minutes, qCount,
                                neg, selectedPublishMode, cutoffsMap, autoGenEnabled, autoGenTime, selectedLanguage);
                    }
                    repo.postSuccess(cb, mode == MODE_CLONE_EXAM ? "Exam cloned (" + id + ")." : "Exam created (" + id + ").");
                } else {
                    repo.updateExamSettings(
                            token, existing.id, name, category, minutes, qCount,
                            neg, selectedPublishMode, cutoffsMap, autoGenEnabled, autoGenTime, selectedLanguage);
                    repo.postSuccess(cb, "Exam settings saved.");
                }
            });
        }
        return true;
    }

    @NonNull
    public static ExamFormValidation validateExamForm(
            @Nullable String name,
            @Nullable String minutesRaw,
            @Nullable String countRaw,
            boolean customNegSelected,
            @Nullable String negRaw,
            boolean manualCutoffSelected,
            @Nullable String[] rawCutoffValues) {
        ExamFormValidation errs = new ExamFormValidation();
        String trimmedName = name != null ? name.trim() : "";
        if (trimmedName.isEmpty()) {
            errs.nameError = "Exam name cannot be empty.";
        }
        try {
            int mins = Integer.parseInt(minutesRaw != null ? minutesRaw.trim() : "");
            if (mins < 1 || mins > 600) {
                errs.minutesError = "Time limit must be between 1 and 600 minutes.";
            }
        } catch (NumberFormatException ex) {
            errs.minutesError = "Enter a valid time limit (1–600 minutes).";
        }
        try {
            int cnt = Integer.parseInt(countRaw != null ? countRaw.trim() : "");
            if (cnt < 1 || cnt > 200) {
                errs.countError = "Questions per test must be between 1 and 200.";
            }
        } catch (NumberFormatException ex) {
            errs.countError = "Enter a valid question count (1–200).";
        }
        if (customNegSelected && (negRaw == null || negRaw.trim().isEmpty())) {
            errs.negError = "Enter a custom negative mark (e.g. 0.25 or 1/4).";
        }
        if (manualCutoffSelected && rawCutoffValues != null) {
            for (int i = 0; i < Math.min(CUTOFF_CATS.length, rawCutoffValues.length); i++) {
                String v = rawCutoffValues[i] != null ? rawCutoffValues[i].trim() : "";
                if (v.isEmpty()) continue;
                try {
                    double d = Double.parseDouble(v);
                    if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0) {
                        errs.cutoffError = CUTOFF_CATS[i] + " cutoff must be 0 or higher.";
                        break;
                    }
                } catch (NumberFormatException ex) {
                    errs.cutoffError = CUTOFF_CATS[i] + " cutoff must be a valid number.";
                    break;
                }
            }
        }
        return errs;
    }

    public static Map<String, Double> buildCutoffOverrideMap(
            boolean manualOverrideEnabled,
            String[] categories,
            String[] rawValues) {
        Map<String, Double> map = new LinkedHashMap<>();
        if (!manualOverrideEnabled || categories == null || rawValues == null) {
            return map;
        }
        int len = Math.min(categories.length, rawValues.length);
        for (int i = 0; i < len; i++) {
            String rawCut = rawValues[i] != null ? rawValues[i].trim() : "";
            if (rawCut.isEmpty()) {
                continue;
            }
            try {
                double val = Double.parseDouble(rawCut);
                if (!Double.isNaN(val) && !Double.isInfinite(val) && val >= 0.0) {
                    map.put(categories[i], val);
                }
            } catch (NumberFormatException ignored) {
                // Non-numeric optional cutoff input is ignored cleanly.
            }
        }
        return map;
    }

    static String formatLanguagePickerLabel(String aiLanguage) {
        String clean = aiLanguage != null ? aiLanguage.trim().toLowerCase(Locale.US) : "";
        if ("hindi".equals(clean)) {
            return "Hindi Only";
        }
        if ("english".equals(clean)) {
            return "English Only";
        }
        return "Bilingual (EN + HI)";
    }

    private static String textOr(@Nullable EditText et, String fallback) {
        if (et == null || et.getText() == null) {
            return fallback;
        }
        String val = et.getText().toString().trim();
        return val.isEmpty() ? fallback : val;
    }
}
