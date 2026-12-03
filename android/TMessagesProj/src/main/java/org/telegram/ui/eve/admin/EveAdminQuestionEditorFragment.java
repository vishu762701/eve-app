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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-native Add / Edit Question fragment replacing legacy AlertDialog forms.
 * Features native A/B/C/D selector, empty initial Topic with exam topic chips,
 * inline AI Format Explanation action, conditional Hindi fields, PYQ toggle/year/paper,
 * inline validation matching backend/src/routes/questions.ts, and Live Student Preview.
 */
public class EveAdminQuestionEditorFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;
    private static final int ID_AI_FORMAT_EXP = 101;
    private static final int ID_PYQ_TOGGLE = 102;
    private static final int ID_TOGGLE_HINDI = 103;
    private static final int ID_DELETE_QUESTION = 201;

    private static final String[] ANSWER_KEYS = new String[] { "A", "B", "C", "D" };

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminExamItem exam;
    @Nullable private final EveAdminModels.AdminQuestionItem existing;
    private final List<String> topicSuggestions;
    @Nullable private final Runnable onSaved;

    private UniversalRecyclerView listView;
    private EditorFormHolder editorForm;
    private StudentPreviewHolder previewCard;
    private PyqFieldsHolder pyqFieldsView;
    private HindiFieldsHolder hindiFieldsView;

    private boolean isPyq;
    private boolean showHindiFields;
    private boolean saving = false;
    private boolean formattingAi = false;
    private boolean destroyed = false;

    private String initialSnapshotKey = "";

    public EveAdminQuestionEditorFragment(
            @NonNull EveAdminModels.AdminExamItem exam,
            @Nullable EveAdminModels.AdminQuestionItem existing,
            @Nullable List<String> existingTopics,
            @Nullable Runnable onSaved) {
        this.exam = exam;
        this.existing = existing;
        this.onSaved = onSaved;
        LinkedHashSet<String> dedupedTopics = new LinkedHashSet<>();
        if (existingTopics != null) {
            for (String t : existingTopics) {
                if (t != null && !t.trim().isEmpty()) {
                    dedupedTopics.add(t.trim());
                }
            }
        }
        this.topicSuggestions = new ArrayList<>(dedupedTopics);
        this.isPyq = existing != null && existing.isPyq;
        boolean examHindi = exam != null && ("hindi".equalsIgnoreCase(exam.aiLanguage) || "bilingual".equalsIgnoreCase(exam.aiLanguage));
        this.showHindiFields = examHindi || (existing != null && existing.hasHindiTranslation());
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && exam != null && super.onFragmentCreate();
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
        setHasOwnBackground(true);

        previewCard = new StudentPreviewHolder(context, getResourceProvider());
        editorForm = new EditorFormHolder(context, getResourceProvider(), topicSuggestions, this::refreshLivePreview);
        pyqFieldsView = new PyqFieldsHolder(context, getResourceProvider(), this::refreshLivePreview);
        hindiFieldsView = new HindiFieldsHolder(context, getResourceProvider(), this::refreshLivePreview);

        if (existing != null) {
            editorForm.bind(existing);
            pyqFieldsView.bind(existing);
            hindiFieldsView.bind(existing);
        } else {
            editorForm.bindNew();
            pyqFieldsView.bindNew();
            hindiFieldsView.bindNew();
        }
        initialSnapshotKey = computeSnapshotKey();
        refreshLivePreview();

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                existing == null ? "Add Question" : "Edit Question",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (hasUnsavedChanges()) {
                                EveAdminUiChrome.showDiscardChangesDialog(
                                        EveAdminQuestionEditorFragment.this,
                                        EveAdminQuestionEditorFragment.this::finishFragment);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_SAVE) {
                            validateAndSave();
                        }
                    }
                },
                () -> {
                    if (editorForm != null) editorForm.updateColors();
                    if (pyqFieldsView != null) pyqFieldsView.updateColors();
                    if (hindiFieldsView != null) hindiFieldsView.updateColors();
                    if (previewCard != null) previewCard.updateColors();
                }
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private String computeSnapshotKey() {
        if (editorForm == null) return "";
        return editorForm.getQuestionText() + "|" + editorForm.getOptionA() + "|" + editorForm.getOptionB()
                + "|" + editorForm.getOptionC() + "|" + editorForm.getOptionD()
                + "|" + editorForm.getCorrectAnswer() + "|" + editorForm.getTopic() + "|" + editorForm.getExplanation()
                + "|" + isPyq + "|" + (pyqFieldsView != null ? pyqFieldsView.getYearText() + "|" + pyqFieldsView.getPaperText() : "")
                + "|" + (hindiFieldsView != null ? hindiFieldsView.getKey() : "");
    }

    private boolean hasUnsavedChanges() {
        return !TextUtils.equals(initialSnapshotKey, computeSnapshotKey());
    }

    private void refreshLivePreview() {
        if (previewCard == null || editorForm == null) return;
        previewCard.bindPreview(
                editorForm.getQuestionText(),
                editorForm.getOptionA(),
                editorForm.getOptionB(),
                editorForm.getOptionC(),
                editorForm.getOptionD(),
                editorForm.getCorrectAnswer(),
                editorForm.getTopic(),
                isPyq,
                pyqFieldsView != null ? pyqFieldsView.getYearText() : "",
                pyqFieldsView != null ? pyqFieldsView.getPaperText() : "",
                showHindiFields && hindiFieldsView != null ? hindiFieldsView.getQuestionHi() : "");
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Question & Options (English)"));
        items.add(UItem.asCustom(editorForm.view));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_AI_FORMAT_EXP,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_bot,
                formattingAi ? "Formatting Explanation with AI..." : "AI Format Explanation",
                "Uses EVE AI to polish or draft the step-by-step solution above",
                null));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Hindi Translation (" + exam.aiLanguage.toUpperCase(Locale.US) + " Exam Mode)"));
        items.add(UItem.asCheck(ID_TOGGLE_HINDI, "Show Hindi Fields").setChecked(showHindiFields));
        if (showHindiFields) {
            items.add(UItem.asCustom(hindiFieldsView.view));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Previous Year Question (PYQ) Tag"));
        items.add(UItem.asCheck(ID_PYQ_TOGGLE, "Previous Year Question (PYQ)").setChecked(isPyq));
        if (isPyq) {
            items.add(UItem.asCustom(pyqFieldsView.view));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Live Student Preview"));
        items.add(UItem.asCustom(previewCard.view));
        items.add(UItem.asShadow(null));

        if (existing != null) {
            items.add(UItem.asHeader("Danger Zone"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_DELETE_QUESTION,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_delete,
                    "Delete Question",
                    "Permanently remove this question from " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                    null));
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_AI_FORMAT_EXP) {
            runAiFormatExplanation();
        } else if (item.id == ID_PYQ_TOGGLE) {
            isPyq = !isPyq;
            refreshLivePreview();
            if (listView != null && listView.adapter != null) listView.adapter.update(true);
        } else if (item.id == ID_TOGGLE_HINDI) {
            showHindiFields = !showHindiFields;
            refreshLivePreview();
            if (listView != null && listView.adapter != null) listView.adapter.update(true);
        } else if (item.id == ID_DELETE_QUESTION && existing != null) {
            confirmDeleteQuestion();
        }
    }

    private void runAiFormatExplanation() {
        if (formattingAi || editorForm == null) return;
        String qText = editorForm.getQuestionText();
        String expText = editorForm.getExplanation();
        if (qText.isEmpty()) {
            editorForm.showErrors(EveAdminQuestionDialogs.validateQuestionFields(
                    qText, editorForm.getOptionA(), editorForm.getOptionB(), editorForm.getOptionC(), editorForm.getOptionD(),
                    editorForm.getCorrectAnswer(), editorForm.getTopic(), expText, false, ""));
            BulletinFactory.of(this).createErrorBulletin("Enter Question Text first.").show();
            return;
        }
        formattingAi = true;
        if (listView != null && listView.adapter != null) listView.adapter.update(true);
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String formatted) {
                if (destroyed) return;
                formattingAi = false;
                if (listView != null && listView.adapter != null) listView.adapter.update(true);
                String clean = formatted != null ? formatted.trim() : "";
                if (clean.isEmpty()) {
                    BulletinFactory.of(EveAdminQuestionEditorFragment.this).createErrorBulletin("AI returned an empty explanation.").show();
                    return;
                }
                editorForm.setExplanation(clean);
                BulletinFactory.of(EveAdminQuestionEditorFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Explanation updated by AI").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                formattingAi = false;
                if (listView != null && listView.adapter != null) listView.adapter.update(true);
                BulletinFactory.of(EveAdminQuestionEditorFragment.this)
                        .createErrorBulletin(message != null ? message : "AI formatting failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.reformatExplanation(token, qText, expText)));
    }

    private void validateAndSave() {
        if (saving || editorForm == null) return;
        String qText = editorForm.getQuestionText();
        String optA = editorForm.getOptionA();
        String optB = editorForm.getOptionB();
        String optC = editorForm.getOptionC();
        String optD = editorForm.getOptionD();
        String ans = editorForm.getCorrectAnswer();
        String topic = editorForm.getTopic();
        String exp = editorForm.getExplanation();
        String yearRaw = pyqFieldsView != null ? pyqFieldsView.getYearText() : "";
        String paper = pyqFieldsView != null ? pyqFieldsView.getPaperText() : "";

        EveAdminQuestionDialogs.QuestionValidationErrors errs =
                EveAdminQuestionDialogs.validateQuestionFields(
                        qText, optA, optB, optC, optD, ans, topic, exp, isPyq, yearRaw);
        editorForm.showErrors(errs);
        if (pyqFieldsView != null) pyqFieldsView.showError(errs.pyqError);
        if (!errs.isValid()) {
            BulletinFactory.of(this).createErrorBulletin(errs.firstSummary()).show();
            return;
        }

        int pyqYear = 0;
        if (isPyq && !yearRaw.isEmpty()) {
            try { pyqYear = Integer.parseInt(yearRaw); } catch (NumberFormatException ignored) {}
        }
        final int finalYear = pyqYear;
        final String qHi = showHindiFields && hindiFieldsView != null ? hindiFieldsView.getQuestionHi() : "";
        final String aHi = showHindiFields && hindiFieldsView != null ? hindiFieldsView.getAHi() : "";
        final String bHi = showHindiFields && hindiFieldsView != null ? hindiFieldsView.getBHi() : "";
        final String cHi = showHindiFields && hindiFieldsView != null ? hindiFieldsView.getCHi() : "";
        final String dHi = showHindiFields && hindiFieldsView != null ? hindiFieldsView.getDHi() : "";
        final String expHi = showHindiFields && hindiFieldsView != null ? hindiFieldsView.getExpHi() : "";

        saving = true;
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                saving = false;
                initialSnapshotKey = computeSnapshotKey();
                BulletinFactory.of(EveAdminQuestionEditorFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                if (onSaved != null) onSaved.run();
                finishFragment();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                saving = false;
                BulletinFactory.of(EveAdminQuestionEditorFragment.this)
                        .createErrorBulletin(message != null ? message : "Save failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            if (existing == null) {
                repo.createQuestionFull(token, exam.id, qText, optA, optB, optC, optD, ans, exp, topic,
                        isPyq, finalYear, paper, qHi, aHi, bHi, cHi, dHi, expHi);
                repo.postSuccess(cb, "Question added");
            } else {
                repo.updateQuestionFull(token, existing.id, exam.id, qText, optA, optB, optC, optD, ans, exp, topic,
                        isPyq, finalYear, paper, qHi, aHi, bHi, cHi, dHi, expHi);
                repo.postSuccess(cb, "Question updated");
            }
        });
    }

    private void confirmDeleteQuestion() {
        Activity act = getParentActivity();
        if (act == null || existing == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Delete Question?")
                .setMessage("Permanently remove this question from " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + "?")
                .setPositiveButton("Delete", (d, w) -> {
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminQuestionEditorFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Question deleted").show();
                            if (onSaved != null) onSaved.run();
                            finishFragment();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminQuestionEditorFragment.this)
                                    .createErrorBulletin(message != null ? message : "Delete failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.deleteQuestion(token, existing.id);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private static final class EditorFormHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final EditTextBoldCursor questionInput, optAInput, optBInput, optCInput, optDInput, topicInput, expInput;
        private final TextView errQ, errA, errB, errC, errD, errAns, errTopic, errExp;
        private final TextView[] ansChips = new TextView[4];
        private final ArrayList<TextView> headers = new ArrayList<>();
        private final ArrayList<TextView> topicChipViews = new ArrayList<>();
        private String selectedAnswer = "A";

        EditorFormHolder(Context context, Theme.ResourcesProvider rp, List<String> suggestions, Runnable onEdited) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(12), dp(16), dp(12));

            addLabel(context, "Question Text *");
            questionInput = addInput(context, "Enter full question stem...", true, onEdited);
            errQ = addErrorView(context);

            addLabel(context, "Option A *");
            optAInput = addInput(context, "Option A", false, onEdited);
            errA = addErrorView(context);

            addLabel(context, "Option B *");
            optBInput = addInput(context, "Option B", false, onEdited);
            errB = addErrorView(context);

            addLabel(context, "Option C *");
            optCInput = addInput(context, "Option C", false, onEdited);
            errC = addErrorView(context);

            addLabel(context, "Option D *");
            optDInput = addInput(context, "Option D", false, onEdited);
            errD = addErrorView(context);

            addLabel(context, "Correct Answer *");
            LinearLayout ansRow = new LinearLayout(context);
            ansRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < 4; i++) {
                final String key = ANSWER_KEYS[i];
                TextView chip = new TextView(context);
                chip.setText("Option " + key);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                chip.setTypeface(AndroidUtilities.bold());
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(6), dp(10), dp(6), dp(10));
                chip.setOnClickListener(v -> {
                    selectedAnswer = key;
                    updateAnswerChipStyles();
                    if (onEdited != null) onEdited.run();
                });
                ansChips[i] = chip;
                ansRow.addView(chip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 4, 0, i == 3 ? 0 : 4, 0));
            }
            view.addView(ansRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
            errAns = addErrorView(context);

            addLabel(context, "Topic (starts empty — pick or type)");
            topicInput = addInput(context, "e.g. Polity, Trigonometry, Reasoning", false, onEdited);
            errTopic = addErrorView(context);

            if (suggestions != null && !suggestions.isEmpty()) {
                android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(context);
                hsv.setHorizontalScrollBarEnabled(false);
                LinearLayout chipBar = new LinearLayout(context);
                chipBar.setOrientation(LinearLayout.HORIZONTAL);
                int maxChips = Math.min(12, suggestions.size());
                for (int i = 0; i < maxChips; i++) {
                    String sug = suggestions.get(i);
                    TextView chip = new TextView(context);
                    chip.setText(sug);
                    chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                    chip.setPadding(dp(10), dp(6), dp(10), dp(6));
                    chip.setOnClickListener(v -> {
                        topicInput.setText(sug);
                        topicInput.setSelection(sug.length());
                        if (onEdited != null) onEdited.run();
                    });
                    topicChipViews.add(chip);
                    chipBar.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 4, 6, 4));
                }
                hsv.addView(chipBar);
                view.addView(hsv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }

            addLabel(context, "Explanation");
            expInput = addInput(context, "Step-by-step explanation (or tap AI Format below)...", true, onEdited);
            errExp = addErrorView(context);

            updateColors();
        }

        private void addLabel(Context ctx, String txt) {
            TextView tv = new TextView(ctx);
            tv.setText(txt);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            tv.setTypeface(AndroidUtilities.bold());
            view.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, headers.isEmpty() ? 0 : 10, 0, 4));
            headers.add(tv);
        }

        private EditTextBoldCursor addInput(Context ctx, String hint, boolean multiline, Runnable onEdited) {
            EditTextBoldCursor et = new EditTextBoldCursor(ctx);
            et.setHint(hint);
            et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            et.setPadding(dp(12), dp(9), dp(12), dp(9));
            et.setCursorSize(dp(19));
            et.setCursorWidth(1.5f);
            if (multiline) {
                et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
                et.setSingleLine(false);
                et.setMinLines(3);
                et.setGravity(Gravity.TOP | Gravity.START);
            } else {
                et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
                et.setSingleLine(true);
            }
            et.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    if (onEdited != null) onEdited.run();
                }
            });
            view.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return et;
        }

        private TextView addErrorView(Context ctx) {
            TextView tv = new TextView(ctx);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            tv.setVisibility(View.GONE);
            view.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));
            return tv;
        }

        void bindNew() {
            questionInput.setText("");
            optAInput.setText("");
            optBInput.setText("");
            optCInput.setText("");
            optDInput.setText("");
            selectedAnswer = "A";
            topicInput.setText("");
            expInput.setText("");
            updateAnswerChipStyles();
        }

        void bind(EveAdminModels.AdminQuestionItem q) {
            questionInput.setText(q.questionText);
            optAInput.setText(q.optionA);
            optBInput.setText(q.optionB);
            optCInput.setText(q.optionC);
            optDInput.setText(q.optionD);
            String ans = q.correctAnswer != null ? q.correctAnswer.trim().toUpperCase(Locale.US) : "A";
            selectedAnswer = ("B".equals(ans) || "C".equals(ans) || "D".equals(ans)) ? ans : "A";
            topicInput.setText(q.topic);
            expInput.setText(q.explanation);
            updateAnswerChipStyles();
        }

        void showErrors(EveAdminQuestionDialogs.QuestionValidationErrors errs) {
            setErr(errQ, errs.questionError);
            setErr(errA, errs.optionAError);
            setErr(errB, errs.optionBError);
            setErr(errC, errs.optionCError);
            setErr(errD, errs.optionDError);
            setErr(errAns, errs.answerError);
            setErr(errTopic, errs.topicError);
            setErr(errExp, errs.explanationError);
        }

        private static void setErr(TextView tv, String msg) {
            if (TextUtils.isEmpty(msg)) {
                tv.setVisibility(View.GONE);
            } else {
                tv.setText(msg);
                tv.setVisibility(View.VISIBLE);
            }
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int hint = Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp);
            int cursor = Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp);
            int fieldBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            int chipBlue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);

            for (TextView tv : headers) tv.setTextColor(blue);
            for (TextView tv : new TextView[] { errQ, errA, errB, errC, errD, errAns, errTopic, errExp }) tv.setTextColor(red);
            for (EditTextBoldCursor et : new EditTextBoldCursor[] {
                    questionInput, optAInput, optBInput, optCInput, optDInput, topicInput, expInput }) {
                et.setTextColor(text);
                et.setHintTextColor(hint);
                et.setCursorColor(cursor);
                et.setBackground(Theme.createRoundRectDrawable(dp(10), fieldBg));
            }
            for (TextView chip : topicChipViews) {
                chip.setTextColor(chipBlue);
                chip.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(chipBlue, 0.12f)));
            }
            updateAnswerChipStyles();
        }

        private void updateAnswerChipStyles() {
            int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            for (int i = 0; i < 4; i++) {
                boolean active = ANSWER_KEYS[i].equals(selectedAnswer);
                ansChips[i].setTextColor(active ? green : text);
                ansChips[i].setBackground(Theme.createRoundRectDrawable(dp(8), active ? Theme.multAlpha(green, 0.18f) : gray));
            }
        }

        String getQuestionText() { return text(questionInput); }
        String getOptionA() { return text(optAInput); }
        String getOptionB() { return text(optBInput); }
        String getOptionC() { return text(optCInput); }
        String getOptionD() { return text(optDInput); }
        String getCorrectAnswer() { return selectedAnswer; }
        String getTopic() { return text(topicInput); }
        String getExplanation() { return text(expInput); }
        void setExplanation(String value) { expInput.setText(value); }

        private static String text(EditTextBoldCursor et) {
            return et.getText() != null ? et.getText().toString().trim() : "";
        }
    }

    private static final class HindiFieldsHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final EditTextBoldCursor qHi, aHi, bHi, cHi, dHi, expHi;

        HindiFieldsHolder(Context context, Theme.ResourcesProvider rp, Runnable onEdited) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(10), dp(16), dp(12));

            qHi = addField(context, "Question (Hindi)", true, onEdited);
            aHi = addField(context, "Option A (Hindi)", false, onEdited);
            bHi = addField(context, "Option B (Hindi)", false, onEdited);
            cHi = addField(context, "Option C (Hindi)", false, onEdited);
            dHi = addField(context, "Option D (Hindi)", false, onEdited);
            expHi = addField(context, "Explanation (Hindi)", true, onEdited);
            updateColors();
        }

        private EditTextBoldCursor addField(Context ctx, String hint, boolean multi, Runnable onEdited) {
            EditTextBoldCursor et = new EditTextBoldCursor(ctx);
            et.setHint(hint);
            et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            et.setPadding(dp(12), dp(9), dp(12), dp(9));
            et.setCursorSize(dp(19));
            et.setCursorWidth(1.5f);
            et.setSingleLine(!multi);
            if (multi) {
                et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
                et.setMinLines(2);
            }
            et.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { if (onEdited != null) onEdited.run(); }
            });
            view.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
            return et;
        }

        void bindNew() {
            for (EditTextBoldCursor et : new EditTextBoldCursor[] { qHi, aHi, bHi, cHi, dHi, expHi }) et.setText("");
        }

        void bind(EveAdminModels.AdminQuestionItem q) {
            qHi.setText(q.questionTextHi);
            aHi.setText(q.optionAHi);
            bHi.setText(q.optionBHi);
            cHi.setText(q.optionCHi);
            dHi.setText(q.optionDHi);
            expHi.setText(q.explanationHi);
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int hint = Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp);
            int cursor = Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp);
            int fieldBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            for (EditTextBoldCursor et : new EditTextBoldCursor[] { qHi, aHi, bHi, cHi, dHi, expHi }) {
                et.setTextColor(text);
                et.setHintTextColor(hint);
                et.setCursorColor(cursor);
                et.setBackground(Theme.createRoundRectDrawable(dp(10), fieldBg));
            }
        }

        String getQuestionHi() { return val(qHi); }
        String getAHi() { return val(aHi); }
        String getBHi() { return val(bHi); }
        String getCHi() { return val(cHi); }
        String getDHi() { return val(dHi); }
        String getExpHi() { return val(expHi); }
        String getKey() { return getQuestionHi() + "|" + getAHi() + "|" + getBHi() + "|" + getCHi() + "|" + getDHi() + "|" + getExpHi(); }
        private static String val(EditTextBoldCursor et) { return et.getText() != null ? et.getText().toString().trim() : ""; }
    }

    private static final class PyqFieldsHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final EditTextBoldCursor yearInput, paperInput;
        private final TextView errView;

        PyqFieldsHolder(Context context, Theme.ResourcesProvider rp, Runnable onEdited) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(8), dp(16), dp(12));

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            yearInput = new EditTextBoldCursor(context);
            yearInput.setHint("Year (e.g. 2023)");
            yearInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            yearInput.setSingleLine(true);
            yearInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            yearInput.setPadding(dp(12), dp(9), dp(12), dp(9));

            paperInput = new EditTextBoldCursor(context);
            paperInput.setHint("Paper / Shift (e.g. CGL Tier 1 Shift 2)");
            paperInput.setSingleLine(true);
            paperInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            paperInput.setPadding(dp(12), dp(9), dp(12), dp(9));

            TextWatcher tw = new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { if (onEdited != null) onEdited.run(); }
            };
            yearInput.addTextChangedListener(tw);
            paperInput.addTextChangedListener(tw);

            row.addView(yearInput, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f, 0, 0, 8, 0));
            row.addView(paperInput, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 2.0f));
            view.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            errView = new TextView(context);
            errView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            errView.setVisibility(View.GONE);
            view.addView(errView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

            updateColors();
        }

        void bindNew() {
            yearInput.setText("");
            paperInput.setText("");
        }

        void bind(EveAdminModels.AdminQuestionItem q) {
            yearInput.setText(q.pyqYear > 0 ? String.valueOf(q.pyqYear) : "");
            paperInput.setText(q.pyqPaper);
        }

        void showError(String msg) {
            if (TextUtils.isEmpty(msg)) errView.setVisibility(View.GONE);
            else { errView.setText(msg); errView.setVisibility(View.VISIBLE); }
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int hint = Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp);
            int cursor = Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp);
            int fieldBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            errView.setTextColor(Theme.getColor(Theme.key_text_RedRegular, rp));
            for (EditTextBoldCursor et : new EditTextBoldCursor[] { yearInput, paperInput }) {
                et.setTextColor(text);
                et.setHintTextColor(hint);
                et.setCursorColor(cursor);
                et.setBackground(Theme.createRoundRectDrawable(dp(10), fieldBg));
            }
        }

        String getYearText() { return yearInput.getText() != null ? yearInput.getText().toString().trim() : ""; }
        String getPaperText() { return paperInput.getText() != null ? paperInput.getText().toString().trim() : ""; }
    }

    private static final class StudentPreviewHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final TextView metaLine, questionView, hindiPreviewView;
        private final TextView[] optionViews = new TextView[4];

        StudentPreviewHolder(Context context, Theme.ResourcesProvider rp) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(14), dp(16), dp(14));

            metaLine = new TextView(context);
            metaLine.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            metaLine.setTypeface(AndroidUtilities.bold());
            view.addView(metaLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            questionView = new TextView(context);
            questionView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            questionView.setTypeface(AndroidUtilities.bold());
            view.addView(questionView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            hindiPreviewView = new TextView(context);
            hindiPreviewView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            hindiPreviewView.setVisibility(View.GONE);
            view.addView(hindiPreviewView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            for (int i = 0; i < 4; i++) {
                optionViews[i] = new TextView(context);
                optionViews[i].setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
                optionViews[i].setPadding(dp(12), dp(8), dp(12), dp(8));
                view.addView(optionViews[i], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
            }
            updateColors();
        }

        void bindPreview(String q, String a, String b, String c, String d, String ans,
                String topic, boolean isPyq, String pyqYear, String pyqPaper, String qHi) {
            StringBuilder meta = new StringBuilder("Q1");
            if (!TextUtils.isEmpty(topic)) meta.append(" \u2022 ").append(topic);
            if (isPyq) {
                meta.append(" \u2022 PYQ");
                if (!TextUtils.isEmpty(pyqYear)) meta.append(" ").append(pyqYear);
                if (!TextUtils.isEmpty(pyqPaper)) meta.append(" (").append(pyqPaper).append(")");
            }
            metaLine.setText(meta.toString());
            questionView.setText(!TextUtils.isEmpty(q) ? q : "Question preview appears here as you type...");
            if (!TextUtils.isEmpty(qHi)) {
                hindiPreviewView.setText(qHi);
                hindiPreviewView.setVisibility(View.VISIBLE);
            } else {
                hindiPreviewView.setVisibility(View.GONE);
            }
            String[] opts = new String[] { a, b, c, d };
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
            int bg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            for (int i = 0; i < 4; i++) {
                boolean isRight = ANSWER_KEYS[i].equals(ans);
                optionViews[i].setText(ANSWER_KEYS[i] + ")  " + (!TextUtils.isEmpty(opts[i]) ? opts[i] : "\u2014"));
                optionViews[i].setTextColor(isRight ? green : text);
                optionViews[i].setBackground(Theme.createRoundRectDrawable(
                        dp(8), isRight ? Theme.multAlpha(green, 0.14f) : bg));
            }
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            metaLine.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            questionView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            hindiPreviewView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        }
    }
}
